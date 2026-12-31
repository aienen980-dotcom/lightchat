package com.lightchat.app.data.db

import com.lightchat.app.LightChatApp
import com.lightchat.app.data.AttachmentStore
import com.lightchat.app.data.backup.RestoreMode
import com.lightchat.app.data.security.SecretCipher
import com.lightchat.app.domain.MemoryUsageSummary
import com.lightchat.app.domain.UsageStatistics
import com.lightchat.app.model.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Rc5StorageTest {
    private val app get() = RuntimeEnvironment.getApplication() as LightChatApp
    private val c get() = app.container

    private suspend fun seed(path: String): String {
        val id = c.conversations.createConversation("Synthetic", null, null).id
        val message = MessageNode("m-$id", id, null, Role.USER, "Hello", attachmentIds = listOf("f-$id"))
        val attachment = Attachment("f-$id", id, message.id, "text", "text/plain", 4L, path, 1L)
        c.conversations.insertMessageWithAttachments(message, listOf(attachment))
        return id
    }

    private fun testFile() = File(app.filesDir, "attachments/sample.doctext").apply {
        parentFile!!.mkdirs()
        writeText("test")
    }

    @Test fun transactionRollbackRetainsChatMemoryAndFile() = runBlocking {
        val file = testFile()
        val id = seed(file.path)
        val m = requireNotNull(c.memories.save(MemoryItem("local", MemoryScope.CONVERSATION, id, content = "tea")))
        LightChatDatabase(app).use { db ->
            db.writableDatabase.execSQL("""CREATE TRIGGER abort_conversation_delete BEFORE DELETE ON conversations
                BEGIN SELECT RAISE(ABORT,'synthetic rollback'); END""")
            try {
                c.conversations.deleteConversation(id)
                fail("expected rollback")
            } catch (_: android.database.sqlite.SQLiteException) {
                assertNotNull(c.conversations.getConversation(id))
                assertNotNull(c.memories.get(m.id))
                assertFalse(c.memories.isTombstoned(m.content))
                assertEquals(1, c.attachments.attachmentsForConversation(id).size)
                assertTrue(file.exists())
            } finally {
                db.writableDatabase.execSQL("DROP TRIGGER abort_conversation_delete")
            }
        }
        c.conversations.deleteConversation(id)
        assertNull(c.memories.get(m.id))
        assertTrue(c.memories.isTombstoned(m.content))
        assertFalse(file.exists())
    }

    @Test fun cleanupKeepsOtherReferencesAndDrainsAfterOverwrite() = runBlocking {
        val empty = c.backup.exportDocument()
        val file = testFile()
        val a = seed(file.path)
        val b = seed(file.path)
        c.conversations.deleteConversation(a)
        assertTrue(file.exists())
        assertEquals(1, c.attachments.attachmentsForConversation(b).size)
        c.backup.restore(empty, RestoreMode.OVERWRITE)
        assertFalse(file.exists())
    }

    @Test fun queuedPathsSurviveRestartAndNeverEscapePrivateStorage() = runBlocking {
        val file = testFile()
        val outside = File(app.filesDir, "untouched.txt").apply { writeText("keep") }
        val a = seed(file.path)
        val b = seed(outside.path)
        LightChatDatabase(app).use { helper ->
            val db = helper.writableDatabase
            db.delete("conversations","id IN (?,?)", arrayOf(a,b))
        }
        assertTrue(file.exists())
        LightChatDatabase(app).use { AttachmentCleanup(it, AttachmentStore(app)).drain() }
        assertFalse(file.exists())
        assertTrue(outside.exists())
    }

    @Test fun usageMatchesThePreviousAggregationWithoutReadingBodies() = runBlocking {
        val empty = c.usageReader.load()
        assertEquals(UsageStatistics.aggregate(emptyList()), empty.first)
        assertEquals(MemoryUsageSummary(), empty.second)
        val id = c.conversations.createConversation("Stats",null,null).id
        val messages = MessageStatus.entries.mapIndexed { i, status ->
            MessageNode("s$i",id,null,Role.ASSISTANT,"body",modelId="test",status=status,
                usage=TokenUsage(promptTokens=100,completionTokens=4,firstTokenMs=123,cachedTokens=20))
        } + MessageNode("suser",id,null,Role.USER,"test",usage=TokenUsage(promptTokens=1))
        messages.forEach { c.conversations.insertMessage(it) }
        requireNotNull(c.memories.save(MemoryItem("stats",content="apricot",
            sources=listOf(MemorySource(id,"suser")), sensitivity=MemorySensitivity.PERSONAL)))
        val actual = c.usageReader.load()
        assertEquals(UsageStatistics.aggregate(messages), actual.first)
        assertEquals(MemoryUsageSummary.from(c.memories.all()), actual.second)
    }

    @Test fun usageScalesToLargeHistoryAndAnOversizedMessageBody() = runBlocking {
        LightChatDatabase(app).use { db ->
            val sql = db.writableDatabase
            val numbers = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<10000) "
            sql.execSQL(numbers + """INSERT INTO conversations(id,title,created_at,updated_at)
                SELECT 'c'||i,'Title',i,i FROM n WHERE i<=1000""")
            sql.execSQL(numbers + """INSERT INTO message_nodes(id,conversation_id,role,content,status,
                created_at,updated_at,model_id,usage_json)
                SELECT 'm'||i,'c'||(1+(i-1)%1000),'ASSISTANT',
                    CASE WHEN i=1 THEN hex(zeroblob(1572864)) ELSE 'Small' END,
                    'COMPLETED',i,i,'synthetic',? FROM n""",
                arrayOf(JsonCodec.encodeUsage(TokenUsage(promptTokens=5, completionTokens=2))))
            sql.execSQL(numbers + """INSERT INTO memories(id,scope_type,category,content,normalized_content,created_at,updated_at)
                SELECT 'r'||i,'GLOBAL','FACT','Sample','sample',i,i FROM n""")
            val (stats, memory) = UsageReader(db).load()
            assertEquals(10_000, stats.requests)
            assertEquals(50_000L, stats.promptTokens)
            assertEquals(20_000L, stats.completionTokens)
            assertEquals(10_000, memory.total)
            assertEquals(10_000, memory.active)
        }
    }

    @Test fun protectedHeadersSurviveEditAndNeverFollowAChangedOrigin() = runBlocking {
        // A synthetic in-memory cipher exercises storage boundaries, not Android Keystore.
        val payloads = mutableListOf<String>()
        val cipher = object : SecretCipher {
            override fun encrypt(plaintext: String) = payloads.size.toString().also { payloads.add(plaintext) }
            override fun decrypt(payload: String) = payloads[payload.toInt()]
        }
        LightChatDatabase(app).use { helper ->
            val repo = SqliteApiProfileRepository(app, helper, cipher)
            val headers = mapOf("X-Subscription-Key" to "test-value", "X-Client-Version" to "1.0")
            val p = repo.saveProfile(ApiProfile(name="test",baseUrl="https://example.invalid",customHeaders=headers))
            assertEquals("", p.customHeaders["X-Subscription-Key"])
            assertEquals(headers, repo.getProfileForNetwork(p.id)!!.customHeaders)
            fun raw() = helper.readableDatabase.rawQuery("SELECT custom_headers FROM api_profiles",null).use {
                assertTrue(it.moveToFirst())
                it.getString(0)
            }
            assertFalse(raw().contains("test-value"))
            helper.writableDatabase.execSQL("UPDATE api_profiles SET custom_headers=?",arrayOf(JsonCodec.encodeHeaders(headers)))
            val migrated = repo.listProfiles().single()
            assertFalse(raw().contains("test-value"))
            val changed = repo.saveProfile(migrated.copy(name="updated"))
            assertEquals(headers, repo.getProfileForNetwork(p.id)!!.customHeaders)
            assertFalse(c.backup.exportJson().contains("test-value"))
            repo.saveProfile(changed.copy(baseUrl="https://another.invalid"))
            assertTrue(repo.getProfileForNetwork(p.id)!!.customHeaders.isEmpty())
        }
    }

    @Test fun migrateFrozenRc4SchemaWithHistory() {
        val resource = requireNotNull(javaClass.getResourceAsStream("/rc4-schema-v7.json"))
        val old = org.json.JSONArray(resource.bufferedReader().use { it.readText() })
        android.database.sqlite.SQLiteDatabase.create(null as android.database.sqlite.SQLiteDatabase.CursorFactory?).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            repeat(old.length()) { db.execSQL(old.getString(it)) }
            db.execSQL("INSERT INTO conversations(id,title,created_at,updated_at) VALUES('c','Keep',1,1)")
            db.execSQL("""INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at)
                VALUES('m','c','USER','hello','COMPLETED',1,1)""")
            db.execSQL("INSERT INTO memory_tombstones VALUES('old','hash',1)")
            LightChatDatabase(app).use { helper -> helper.onUpgrade(db, 7, 8) }
            fun query(sql: String) = db.rawQuery(sql, null).use { assertTrue(it.moveToFirst()); it.getString(0) }
            assertEquals("hello", query("SELECT content FROM message_nodes WHERE id='m'"))
            assertEquals("hash", query("SELECT content_hash FROM memory_tombstones WHERE memory_id='old'"))
            assertEquals("0", query("SELECT count(*) FROM memory_deletion_scopes"))
            assertEquals("0", query("SELECT count(*) FROM pending_file_deletions"))
            assertEquals("ok", query("PRAGMA integrity_check"))
            db.rawQuery("PRAGMA foreign_key_check", null).use { assertFalse(it.moveToFirst()) }
        }
    }

    @Test fun bulkDeleteBlocksStaleEditAndOnlyMatchesCopiesInOriginalScope() = runBlocking {
        val id = c.conversations.createConversation("Synthetic", null, null).id
        val repo = c.memories
        val item = requireNotNull(repo.save(MemoryItem("first", content = "matched content")))
        val old = c.backup.exportDocument()
        repo.deleteAll()
        assertNull(repo.save(item.copy(content = "late edit")))
        val original = old.data.memories.single()
        val other = original.copy(id = "other", scope = "CONVERSATION", scopeId = id)
        val doc = old.copy(data = old.data.copy(memories = listOf(original, original.copy(id = "copy"), other)))
        val result = c.backup.restore(doc, RestoreMode.MERGE)
        assertEquals(setOf("first", "copy"), result.protectedMemoryIds)
        assertNotNull(repo.get("other"))
        assertNull(repo.get("copy"))
        assertEquals(0, c.backup.plan(doc, RestoreMode.MERGE).memoriesAdded)
        c.backup.restore(old, RestoreMode.OVERWRITE)
        assertEquals(item.content, repo.get(item.id)?.content)
    }

    @Test fun restoreRechecksDeletionEvenAfterSuccessfulPreview() = runBlocking {
        val repo = c.memories
        val old = requireNotNull(repo.save(MemoryItem("old", content = "apricots")))
        val doc = c.backup.exportDocument()
        val incoming = doc.copy(data = doc.data.copy(memories = listOf(doc.data.memories.single().copy(id = "different"))))
        assertEquals(1, c.backup.plan(incoming, RestoreMode.MERGE).memoriesAdded)
        assertTrue(repo.delete(old.id))
        assertEquals(0, c.backup.restore(incoming, RestoreMode.MERGE).memoriesAdded)
        assertNull(repo.get("different"))
    }

    @Test fun mergeCannotAttachMemoryToMissingBranchOfExistingChat() = runBlocking {
        val id = seed(testFile().path)
        val repo = c.memories
        requireNotNull(repo.save(MemoryItem("seed", content = "Synthetic", sources = listOf(MemorySource(id, "m-"+id)))))
        val old = c.backup.exportDocument()
        val newBranch = old.data.messages.single().copy(id = "missing")
        val memory = old.data.memories.single().copy(id = "incoming",
            sources = listOf(com.lightchat.app.data.backup.BackupMemorySource(id, "missing")))
        val incoming = old.copy(data = old.data.copy(messages = old.data.messages + newBranch, memories = listOf(memory)))
        assertEquals(setOf("incoming"), c.backup.plan(incoming, RestoreMode.MERGE).missingSourceMemoryIds)
        assertEquals(0, c.backup.restore(incoming, RestoreMode.MERGE).memoriesAdded)
        assertNull(repo.get("incoming"))
        LightChatDatabase(app).use { db ->
            db.writableDatabase.execSQL("UPDATE memory_sources SET message_id='orphan'")
        }
        val exported = com.lightchat.app.data.backup.BackupCodec.decode(c.backup.exportJson())
        assertTrue(exported.data.memories.single().sources.isEmpty())
        assertEquals(1, repo.get("seed")!!.sources.size)
    }
}
