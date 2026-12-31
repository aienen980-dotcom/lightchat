package com.lightchat.app

import android.content.Context
import com.lightchat.app.data.ApiProfileRepository
import com.lightchat.app.data.AppPreferences
import com.lightchat.app.data.AttachmentRepository
import com.lightchat.app.data.AttachmentStore
import com.lightchat.app.data.OrdinaryTurnRepository
import com.lightchat.app.data.MemoryRepository
import com.lightchat.app.data.MemoryPrivacyController
import com.lightchat.app.data.MemoryPrivacyPreferences
import com.lightchat.app.data.ProcessChatRecovery
import com.lightchat.app.data.SearchSettingsRepository
import com.lightchat.app.data.backup.BackupManager
import com.lightchat.app.data.backup.RestoreAdmissionGate
import com.lightchat.app.data.db.LightChatDatabase
import com.lightchat.app.data.db.SqliteApiProfileRepository
import com.lightchat.app.data.db.SqliteAttachmentRepository
import com.lightchat.app.data.db.SqliteConversationRepository
import com.lightchat.app.data.db.SqliteMemoryRepository
import com.lightchat.app.data.db.SqliteMemoryProposalRepository
import com.lightchat.app.data.security.KeystoreSecretCipher
import com.lightchat.app.network.ModelClientRouter
import com.lightchat.app.network.search.SearchClient
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Manual dependency container. Keeping wiring here avoids a DI framework and
 * makes the dependency graph explicit in a small application.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val preferences = AppPreferences(appContext)
    val memoryPrivacy = MemoryPrivacyController(MemoryPrivacyPreferences(appContext))

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        // Never silently replay a request that may already have been billed.
        .retryOnConnectionFailure(false)
        .build()

    private val database = LightChatDatabase(appContext)
    private val cipher = KeystoreSecretCipher(appContext)

    internal val usageReader = com.lightchat.app.data.db.UsageReader(database)
    val apiProfiles: ApiProfileRepository =
        SqliteApiProfileRepository(appContext, database, cipher)
    val attachmentStore = AttachmentStore(appContext)
    private val conversationStorage = SqliteConversationRepository(database, memoryPrivacy, attachmentStore)
    val conversations: OrdinaryTurnRepository = conversationStorage
    val attachments: AttachmentRepository =
        SqliteAttachmentRepository(database)
    val memories: MemoryRepository =
        SqliteMemoryRepository(database, memoryPrivacy)
    val modelClients = ModelClientRouter(httpClient)
    val searchSettings = SearchSettingsRepository(preferences, cipher)
    val searchClient = SearchClient(httpClient)
    val restoreAdmission = RestoreAdmissionGate()
    internal val chatRecovery = ProcessChatRecovery(
        restoreAdmission::currentEpoch,
        startupRepair = {
            conversations.markStaleStreamingAsInterrupted()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                com.lightchat.app.data.db.AttachmentCleanup(database, attachmentStore).drain()
            }
        },
        recoverOwned = { row -> conversationStorage.recoverUnsettledOrdinary(
            row, appContext.getString(R.string.chat_run_saved_recover),
        ) },
    )
    internal val memoryProposals = SqliteMemoryProposalRepository(database, memoryPrivacy, restoreAdmission)
    val backup = BackupManager(appContext, database, preferences, restoreAdmission) {
        memoryPrivacy.revokeAllSensitive()
        memoryPrivacy.revokeAllToolSessions()
    }
}
