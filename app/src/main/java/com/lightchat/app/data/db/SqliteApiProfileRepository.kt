package com.lightchat.app.data.db

import android.content.Context
import android.content.ContentValues
import com.lightchat.app.data.security.SecretCipherException
import android.database.sqlite.SQLiteDatabase
import com.lightchat.app.data.ApiProfileRepository
import com.lightchat.app.data.db.LightChatSchema.ApiProfiles
import com.lightchat.app.data.db.LightChatSchema.Models
import com.lightchat.app.data.security.SecretCipher
import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.ModelSource
import com.lightchat.app.network.RemoteModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * SQLite-backed [ApiProfileRepository].
 *
 * Security contract:
 * - only the encrypted API key is ever written (`api_key_ciphertext`); the
 *   plaintext exists in memory only for the duration of [saveProfile] (input)
 *   and [getProfileForNetwork] (output);
 * - metadata reads ([listProfiles], [getProfile]) never decrypt and always
 *   return `apiKey = null` with a truthful `hasApiKey`;
 * - nothing in this class logs keys, ciphertext or profile rows.
 *
 * Every method hops to [Dispatchers.IO]; suspend entry points are safe to call
 * from the main thread.
 */
class SqliteApiProfileRepository(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val database: LightChatDatabase,
    private val cipher: SecretCipher,
) : ApiProfileRepository {

    private fun metadata(row: ApiProfileRecord): ApiProfile = RecordMapping.toApiProfile(row).copy(
        customHeaders = ProfileHeaders.metadata(row.customHeadersJson),
    )

    // Upgrade legacy JSON only after successful encryption. A compare-and-set
    // prevents a concurrent profile edit or restore from being overwritten.
    private fun protectLegacy(row: ApiProfileRecord) {
        if (!ProfileHeaders.needsProtection(row.customHeadersJson)) return
        try {
            val protected = ProfileHeaders.protect(JsonCodec.decodeHeaders(row.customHeadersJson), cipher)
            database.writableDatabase.update(ApiProfiles.TABLE, ContentValues().apply {
                put(ApiProfiles.CUSTOM_HEADERS, protected)
            }, "id=? AND custom_headers=? AND updated_at=?",
                arrayOf(row.id, row.customHeadersJson, row.updatedAt.toString()))
        } catch (_: SecretCipherException) {
            // Keep legacy data intact and retry when Keystore becomes available.
        }
    }

    override suspend fun listProfiles(): List<ApiProfile> = withContext(Dispatchers.IO) {
        val rows = database.readableDatabase.query(
            ApiProfiles.TABLE,
            null,
            null,
            null,
            null,
            null,
            "${ApiProfiles.CREATED_AT} ASC, ${ApiProfiles.ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(cursor.readApiProfileRecord())
                }
            }
        }
        rows.map { protectLegacy(it); metadata(it) }
    }

    override suspend fun getProfile(id: String): ApiProfile? = withContext(Dispatchers.IO) {
        findProfileRecord(database.readableDatabase, id)?.let { protectLegacy(it); metadata(it) }
    }

    override suspend fun getProfileForNetwork(id: String): ApiProfile? = withContext(Dispatchers.IO) {
        val record = findProfileRecord(database.readableDatabase, id) ?: return@withContext null
        protectLegacy(record)
        val stored = record.apiKeyCiphertext?.takeIf { it.isNotBlank() }
        // May throw SecretCipherException (safe message) when the Keystore key is
        // missing/invalidated or the payload was tampered with. Deliberately not
        // swallowed: callers must show "re-enter the key" instead of sending an
        // unauthenticated request.
        val apiKey = stored?.let(cipher::decrypt)
        RecordMapping.toApiProfile(record, apiKey = apiKey).copy(
            customHeaders = ProfileHeaders.network(record.customHeadersJson, cipher),
        )
    }

    override suspend fun saveProfile(
        profile: ApiProfile,
        newApiKey: String?,
        clearApiKey: Boolean,
        defaultModelExplicitlySelected: Boolean,
    ): ApiProfile = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            val id = profile.id.trim().ifEmpty { UUID.randomUUID().toString() }
            val existing = findProfileRecord(db, id)
            val createdAt = existing?.createdAt
                ?: profile.createdAt.takeIf { it > 0L }
                ?: now
            val saved = existing?.let { RecordMapping.toApiProfile(it) }
            val credentials = ProfileCredentialPolicy.resolveWrite(existing, profile, newApiKey, clearApiKey, cipher::encrypt)
            val invalidateRemote = ProfileCredentialPolicy.shouldInvalidateRemoteModels(saved, profile)
            val inheritedWasRemote = invalidateRemote && saved?.defaultModelId?.let {
                modelIsRemote(db, id, it)
            } == true
            val defaultModelId = ProfileCredentialPolicy.defaultModelAfterRebind(
                saved, profile, inheritedWasRemote, defaultModelExplicitlySelected,
            )
            val version = ProfileCredentialPolicy.nextVersion(now, existing?.updatedAt)
            val priorHeaders = existing?.customHeadersJson
            val protectedHeaders = when {
                priorHeaders != null && ProfileCredentialPolicy.sameBinding(requireNotNull(saved), profile) &&
                    credentials.headers == ProfileHeaders.metadata(priorHeaders) -> {
                    if (ProfileHeaders.needsProtection(priorHeaders)) {
                        ProfileHeaders.protect(JsonCodec.decodeHeaders(priorHeaders), cipher)
                    } else priorHeaders
                }
                else -> ProfileHeaders.protect(credentials.headers, cipher)
            }
            val record = RecordMapping.toApiProfileRecord(
                profile = profile.copy(customHeaders = credentials.headers, defaultModelId = defaultModelId),
                id = id,
                apiKeyCiphertext = credentials.ciphertext,
                createdAt = createdAt,
                updatedAt = version,
            ).copy(customHeadersJson = protectedHeaders)
            if (existing == null) {
                db.insertOrThrow(ApiProfiles.TABLE, null, record.toContentValues())
            } else {
                // Plain UPDATE rather than INSERT OR REPLACE: REPLACE deletes the
                // row first, which would cascade-delete the profile's models.
                check(db.update(
                    ApiProfiles.TABLE,
                    record.toContentValues(),
                    "${ApiProfiles.ID} = ?",
                    arrayOf(id),
                ) == 1)
            }

            // A successful rebind invalidates provider-advertised capability/remote
            // rows, never manual models or conversation history. A rejected or failed
            // rebind rolls back this deletion together with the credential/profile row.
            if (invalidateRemote) deleteRemoteModels(db, id)

            // Explicit or retained manual defaults still have a MANUAL row when needed.
            val defaultModel = ModelMerge.manualDefaultRecord(id, record.defaultModelId, version)
            if (defaultModel != null && !modelExists(db, id, defaultModel.modelId)) {
                db.insertOrThrow(Models.TABLE, null, defaultModel.toContentValues())
            }

            db.setTransactionSuccessful()
            metadata(record)
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun deleteProfile(id: String): Unit = withContext(Dispatchers.IO) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            // Models are owned by the profile. Conversations keep their profile_id/
            // model_id columns (no FK) so history is never deleted with a profile.
            db.delete(Models.TABLE, "${Models.PROFILE_ID} = ?", arrayOf(id))
            db.delete(ApiProfiles.TABLE, "${ApiProfiles.ID} = ?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun listModels(profileId: String): List<ModelInfo> = withContext(Dispatchers.IO) {
        database.readableDatabase.query(
            Models.TABLE,
            null,
            "${Models.PROFILE_ID} = ?",
            arrayOf(profileId),
            null,
            null,
            "CASE WHEN ${Models.SOURCE} = '${ModelSource.MANUAL.name}' THEN 0 ELSE 1 END, " +
                "${Models.MODEL_ID} COLLATE NOCASE ASC, ${Models.MODEL_ID} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(RecordMapping.toModelInfo(cursor.readModelRecord()))
                }
            }
        }
    }

    override suspend fun saveFetchedModels(expected: ApiProfile, models: List<RemoteModel>): ApiProfile? =
        withContext(Dispatchers.IO) {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                val existing = findProfileRecord(db, expected.id) ?: return@withContext null
                val current = metadata(existing)
                // Exact committed snapshot check in the same transaction as all model/default
                // writes. A response from an older origin/protocol/key revision is discarded.
                if (!ProfileCredentialPolicy.canCommitFetch(expected, current)) return@withContext null
                val version = ProfileCredentialPolicy.nextVersion(System.currentTimeMillis(), existing.updatedAt)
                deleteRemoteModels(db, expected.id)
                val manualIds = queryManualModelIds(db, expected.id)
                val records = ModelMerge.remoteRecords(expected.id, models, version, manualIds)
                for (record in records) {
                    db.insertOrThrow(Models.TABLE, null, record.toContentValues())
                }
                val selectedIds = models.mapNotNull { it.id.trim().ifEmpty { null } }.toSet()
                val currentDefault = current.defaultModelId?.trim()?.ifEmpty { null }
                val defaultSurvives = currentDefault != null &&
                    (currentDefault in manualIds || currentDefault in selectedIds)
                val autoDefault = if (!defaultSurvives) {
                    models.firstNotNullOfOrNull { it.id.trim().ifEmpty { null } }
                } else null
                val updated = existing.copy(
                    defaultModelId = autoDefault ?: existing.defaultModelId,
                    updatedAt = version,
                )
                check(db.update(ApiProfiles.TABLE, updated.toContentValues(),
                    "${ApiProfiles.ID} = ?", arrayOf(expected.id)) == 1)
                db.setTransactionSuccessful()
                metadata(updated)
            } finally {
                db.endTransaction()
            }
        }

    override suspend fun saveModel(model: ModelInfo) = withContext(Dispatchers.IO) {
        val record = RecordMapping.toModelRecord(model, System.currentTimeMillis())
        require(record.profileId.isNotEmpty()) { "profileId must not be blank" }
        require(record.modelId.isNotEmpty()) { "modelId must not be blank" }
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            val values = record.toContentValues()
            val updated = db.update(
                Models.TABLE,
                values,
                "${Models.PROFILE_ID} = ? AND ${Models.MODEL_ID} = ?",
                arrayOf(record.profileId, record.modelId),
            )
            if (updated == 0) {
                db.insertOrThrow(Models.TABLE, null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override suspend fun deleteModel(profileId: String, modelId: String): Unit = withContext(Dispatchers.IO) {
        val normalizedProfileId = profileId.trim()
        val normalizedModelId = Normalization.modelId(modelId)
        if (normalizedProfileId.isEmpty() || normalizedModelId == null) return@withContext
        database.writableDatabase.delete(
            Models.TABLE,
            "${Models.PROFILE_ID} = ? AND ${Models.MODEL_ID} = ?",
            arrayOf(normalizedProfileId, normalizedModelId),
        )
    }

    private fun findProfileRecord(db: SQLiteDatabase, id: String): ApiProfileRecord? =
        db.query(
            ApiProfiles.TABLE,
            null,
            "${ApiProfiles.ID} = ?",
            arrayOf(id),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.readApiProfileRecord() else null
        }

    private fun deleteRemoteModels(db: SQLiteDatabase, profileId: String) {
        db.delete(Models.TABLE,
            "${Models.PROFILE_ID} = ? AND ${Models.SOURCE} = ?",
            arrayOf(profileId, ModelSource.REMOTE.name))
    }

    private fun modelIsRemote(db: SQLiteDatabase, profileId: String, modelId: String): Boolean =
        db.query(
            Models.TABLE, arrayOf(Models.SOURCE),
            "${Models.PROFILE_ID} = ? AND ${Models.MODEL_ID} = ?",
            arrayOf(profileId, modelId), null, null, null, "1",
        ).use { cursor -> cursor.moveToFirst() && cursor.getString(0) == ModelSource.REMOTE.name }

    private fun modelExists(db: SQLiteDatabase, profileId: String, modelId: String): Boolean =
        db.query(
            Models.TABLE,
            arrayOf(Models.MODEL_ID),
            "${Models.PROFILE_ID} = ? AND ${Models.MODEL_ID} = ?",
            arrayOf(profileId, modelId),
            null,
            null,
            null,
            "1",
        ).use { cursor -> cursor.moveToFirst() }

    private fun queryManualModelIds(db: SQLiteDatabase, profileId: String): Set<String> =
        db.query(
            Models.TABLE,
            arrayOf(Models.MODEL_ID),
            "${Models.PROFILE_ID} = ? AND ${Models.SOURCE} = ?",
            arrayOf(profileId, ModelSource.MANUAL.name),
            null,
            null,
            null,
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.let { add(it) }
                }
            }
        }
}
