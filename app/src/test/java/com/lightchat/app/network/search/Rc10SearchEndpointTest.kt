package com.lightchat.app.network.search

import com.lightchat.app.data.backup.BackupCodec
import com.lightchat.app.data.backup.BackupData
import com.lightchat.app.data.backup.BackupDocument
import com.lightchat.app.data.backup.BackupFormatException
import com.lightchat.app.data.backup.BackupSettings
import com.lightchat.app.model.SearchAdapter
import org.junit.Assert.*
import org.junit.Test

class Rc10SearchEndpointTest {
    private val normal = "https://search.example.org/rss?lang=zh&q=python&keyword=release"
    private val fixture = "synthetic-marker"

    @Test fun decodedCredentialNamesCannotBeStoredAsSearchEndpointParameters() {
        assertEquals(normal, SearchEndpoint.normalize(normal, false))
        for (name in listOf("api_key", "ApiKey", "access_token", "token", "authorization", "%61pi_key")) {
            val url = "$normal&$name=$fixture"
            val error = assertThrows(IllegalArgumentException::class.java) { SearchEndpoint.normalize(url, false) }
            assertFalse(error.message.orEmpty().contains(fixture))
            assertNull(SearchEndpoint.validOrNull(url, false))
        }
    }

    @Test fun endpointCredentialsCannotEnterExportOrReturnThroughBackupRestore() {
        val settings = BackupSettings(
            themeMode = "SYSTEM", defaultProfileId = null, searchAdapter = SearchAdapter.BING.name,
            searchEndpoint = normal, searchAllowInsecureHttp = false, searchMaxResults = 30,
            searchTimeoutSeconds = 15, searchModes = emptyMap(), thinkingLevels = emptyMap(),
            lastConversationId = null,
        )
        val good = BackupDocument(BackupDocument.FORMAT, BackupDocument.SCHEMA_VERSION, 1_000L,
            false, BackupData(emptyList(), emptyList(), emptyList(), emptyList(), settings))
        val encoded = BackupCodec.encode(good)
        assertEquals(good, BackupCodec.decode(encoded))
        val unsafe = "$normal&api_key=$fixture"
        val bad = good.copy(data = good.data.copy(settings = settings.copy(searchEndpoint = unsafe)))
        val exportError = assertThrows(BackupFormatException::class.java) { BackupCodec.encode(bad) }
        val importError = assertThrows(BackupFormatException::class.java) {
            BackupCodec.decode(encoded.replace(normal, unsafe))
        }
        for (error in listOf(exportError, importError)) assertFalse(error.message.orEmpty().contains(fixture))
    }
}
