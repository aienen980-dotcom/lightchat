package com.lightchat.app.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedAttachmentImportTest {
    @Test fun delayedImportFromPreviousDraftIsDeletedWithoutDelivery() = runBlocking {
        val draft = ComposerDraftSession()
        val token = draft.current.token
        val written = CompletableDeferred<String>()
        val attached = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeAttachmentImport(
                isCurrent = { draft.isCurrent(token) },
                importer = { Result.success(written.await()) },
                onFailure = { error("unexpected failure: $it") },
                deleteUnclaimed = { deleted += it },
            ) { file, claim ->
                if (claim()) attached += file
            }
        }

        draft.rotateScope()
        written.complete("old-image.jpg")
        job.join()
        assertTrue(attached.isEmpty())
        assertEquals(listOf("old-image.jpg"), deleted)
    }

    @Test fun scopeChangeDuringPostImportProcessingRejectsClaimAndDeletes() = runBlocking {
        val draft = ComposerDraftSession()
        val token = draft.current.token
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val attached = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeAttachmentImport(
                isCurrent = { draft.isCurrent(token) },
                importer = { Result.success("old-document.doctext") },
                onFailure = { error("unexpected failure: $it") },
                deleteUnclaimed = { deleted += it },
            ) { file, claim ->
                ready.complete(Unit)
                release.await()
                if (claim()) attached += file
            }
        }

        ready.await()
        draft.rotateScope()
        release.complete(Unit)
        job.join()
        assertTrue(attached.isEmpty())
        assertEquals(listOf("old-document.doctext"), deleted)
    }

    @Test fun typingDuringImportKeepsSameScopeAndDoesNotDeleteClaimedFile() = runBlocking {
        val draft = ComposerDraftSession()
        val token = draft.current.token
        val written = CompletableDeferred<String>()
        val attached = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeAttachmentImport(
                isCurrent = { draft.isCurrent(token) },
                importer = { Result.success(written.await()) },
                onFailure = { error("unexpected failure: $it") },
                deleteUnclaimed = { deleted += it },
            ) { file, claim ->
                if (claim()) attached += file
            }
        }

        draft.updateText("caption")
        written.complete("current-image.jpg")
        job.join()
        assertEquals(listOf("current-image.jpg"), attached)
        assertTrue(deleted.isEmpty())
    }

    @Test fun cancelledImporterDeletesFileEvenWhenWriteCompletesAfterCancellation() = runBlocking {
        val written = CompletableDeferred<String>()
        val attached = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeAttachmentImport(
                isCurrent = { true },
                importer = { Result.success(written.await()) },
                onFailure = { error("unexpected failure: $it") },
                deleteUnclaimed = { deleted += it },
            ) { file, claim ->
                if (claim()) attached += file
            }
        }
        job.cancel()
        written.complete("cancelled-image.jpg")
        job.join()

        assertTrue(attached.isEmpty())
        assertEquals(listOf("cancelled-image.jpg"), deleted)
    }

    @Test fun staleFailureDoesNotShowErrorInNewConversation() = runBlocking {
        val draft = ComposerDraftSession()
        val token = draft.current.token
        val result = CompletableDeferred<Result<String>>()
        val errors = mutableListOf<Throwable?>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            consumeAttachmentImport(
                isCurrent = { draft.isCurrent(token) },
                importer = { result.await() },
                onFailure = { errors += it },
                deleteUnclaimed = { error("nothing imported") },
            ) { _, _ -> error("nothing imported") }
        }

        draft.rotateScope()
        result.complete(Result.failure(IllegalArgumentException("bad file")))
        job.join()
        assertTrue(errors.isEmpty())
    }
}
