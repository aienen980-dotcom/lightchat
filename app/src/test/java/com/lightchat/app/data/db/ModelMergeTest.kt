package com.lightchat.app.data.db

import com.lightchat.app.model.ModelSource
import com.lightchat.app.network.RemoteModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelMergeTest {

    @Test
    fun `default model record is manual and trims the id`() {
        val record = ModelMerge.manualDefaultRecord("p1", "  gpt-4o  ", 123L)
        assertEquals(
            ModelRecord(
                profileId = "p1",
                modelId = "gpt-4o",
                source = ModelSource.MANUAL.name,
                updatedAt = 123L,
            ),
            record,
        )
    }

    @Test
    fun `blank default model produces no record`() {
        assertNull(ModelMerge.manualDefaultRecord("p1", null, 1L))
        assertNull(ModelMerge.manualDefaultRecord("p1", "", 1L))
        assertNull(ModelMerge.manualDefaultRecord("p1", "   ", 1L))
    }

    @Test
    fun `duplicate remote ids collapse preserving first seen order`() {
        val collapsed = ModelMerge.dedupeRemote(
            listOf(
                RemoteModel(id = "b", displayName = "Bee"),
                RemoteModel(id = "a", displayName = "Aye"),
                RemoteModel(id = "b", displayName = "Bee duplicate"),
                RemoteModel(id = "  "),
                RemoteModel(id = " a "),
            ),
        )
        assertEquals(listOf("b", "a"), collapsed.map { it.id })
        assertEquals("Bee", collapsed.first().displayName)
        assertEquals("Aye", collapsed.last().displayName)
    }

    @Test
    fun `duplicate remote ids take the first non blank display name`() {
        val collapsed = ModelMerge.dedupeRemote(
            listOf(
                RemoteModel("m", displayName = "  "),
                RemoteModel("m", displayName = "Name"),
                RemoteModel("m", displayName = "Other"),
            ),
        )
        assertEquals(1, collapsed.size)
        assertEquals("Name", collapsed.single().displayName)
    }

    @Test
    fun `remote records are remote rows excluding manual ids`() {
        val records = ModelMerge.remoteRecords(
            profileId = "p1",
            models = listOf(
                RemoteModel("a", "A"),
                RemoteModel("manual"),
                RemoteModel("a", "A2"),
                RemoteModel("b"),
            ),
            now = 555L,
            manualModelIds = setOf("manual"),
        )
        assertEquals(listOf("a", "b"), records.map { it.modelId })
        records.forEach {
            assertEquals("p1", it.profileId)
            assertEquals(ModelSource.REMOTE.name, it.source)
            assertEquals(555L, it.updatedAt)
            assertNull(it.contextWindow)
            assertNull(it.maxOutputTokens)
            assertNull(it.capabilitiesJson)
        }
        assertEquals("A", records.first().displayName)
        assertNull(records.last().displayName)
    }

    @Test
    fun `duplicate remote ids keep the first non blank capabilities json`() {
        val collapsed = ModelMerge.dedupeRemote(
            listOf(
                RemoteModel("m", capabilitiesJson = "  "),
                RemoteModel("m", capabilitiesJson = """{"vision":false}"""),
                RemoteModel("m", capabilitiesJson = """{"vision":true}"""),
            ),
        )
        assertEquals(1, collapsed.size)
        assertEquals("""{"vision":false}""", collapsed.single().capabilitiesJson)
    }

    @Test
    fun `remote records carry capabilities json and drop blank values`() {
        val records = ModelMerge.remoteRecords(
            profileId = "p1",
            models = listOf(
                RemoteModel("a", capabilitiesJson = """{"vision":true,"tools":true}"""),
                RemoteModel("b", capabilitiesJson = "   "),
            ),
            now = 10L,
            manualModelIds = emptySet(),
        )
        assertEquals("""{"vision":true,"tools":true}""", records[0].capabilitiesJson)
        assertNull(records[1].capabilitiesJson)
    }

    @Test
    fun `empty remote list produces no rows`() {
        assertTrue(ModelMerge.remoteRecords("p1", emptyList(), 1L, emptySet()).isEmpty())
    }
}
