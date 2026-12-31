package com.lightchat.app.ui.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.*
import org.junit.Test

class PendingThumbnailPolicyTest {
    private fun assertSample(expected: Int, width: Int, height: Int, target: Int) {
        val sample = PendingThumbnailPolicy.sampleSize(width,height,target)!!
        assertEquals(expected, sample)
        assertEquals(0, sample and (sample - 1))
        val estimatedWidth = ((width.toLong() + sample - 1) / sample).toInt()
        val estimatedHeight = ((height.toLong() + sample - 1) / sample).toInt()
        assertTrue(estimatedWidth <= 512)
        assertTrue(estimatedHeight <= 512)
        assertTrue(estimatedWidth.toLong() * estimatedHeight * 4L <= 1_048_576L)
    }

    @Test fun importedLandscapePanoramaIsBoundedEvenWhenShortSideWouldNotSample() =
        assertSample(4, 2048, 239, 120)

    @Test fun importedPortraitPanoramaIsBoundedEvenWhenShortSideWouldNotSample() =
        assertSample(4, 239, 2048, 120)

    @Test fun oddDimensionsRoundUpConservativelyAtHardLimit() =
        assertSample(2, 513, 17, 120)

    @Test fun extremePositiveMetadataCannotOverflowSampleOrCap() =
        assertSample(4_194_304, Int.MAX_VALUE, 1, 120)

    @Test fun ordinarySquareRetainsExistingTargetSampling() =
        assertSample(16, 2048, 2048, 120)

    @Test fun smallImageIsNotNeedlesslyDownsampled() =
        assertSample(1, 100, 80, 120)

    @Test fun exactLimitAtLargeTargetCanStayUnscaled() =
        assertSample(1, 512, 512, 512)

    @Test fun invalidMetadataAndTargetDoNotRequestDecode() {
        assertNull(PendingThumbnailPolicy.sampleSize(0, 100, 40))
        assertNull(PendingThumbnailPolicy.sampleSize(100, -1, 40))
        assertNull(PendingThumbnailPolicy.sampleSize(100, 100, 0))
    }

    @Test fun actualDecodedAllocationMustAlsoFitLimit() {
        assertTrue(PendingThumbnailPolicy.acceptsDecoded(512,512,1_048_576))
        assertFalse(PendingThumbnailPolicy.acceptsDecoded(513,1,2052))
        assertFalse(PendingThumbnailPolicy.acceptsDecoded(512,512,1_048_577))
        assertFalse(PendingThumbnailPolicy.acceptsDecoded(0,10,40))
        assertFalse(PendingThumbnailPolicy.acceptsDecoded(10,10,0))
    }

    @Test fun ownerAndRebindingGenerationPreventOldChipResult() {
        val bindings=PendingThumbnailBinding<Pair<String,String>>()
        val a1=bindings.begin("draft-a" to "file-a")!!
        assertTrue(bindings.isCurrent(a1))
        assertNull(bindings.begin("draft-a" to "file-a"))
        val b=bindings.begin("draft-b" to "file-a")!!
        assertFalse(bindings.isCurrent(a1))
        assertTrue(bindings.isCurrent(b))
        val a2=bindings.begin("draft-a" to "file-a")!!
        assertFalse(bindings.isCurrent(a1))
        assertTrue(bindings.isCurrent(a2))
        val changed=bindings.begin("draft-a" to "different-file")!!
        assertFalse(bindings.isCurrent(a2))
        assertTrue(bindings.isCurrent(changed))
        bindings.invalidate()
        assertFalse(bindings.isCurrent(changed))
        assertNotNull(bindings.begin("draft-a" to "different-file"))
    }

    // A deterministic, inline marker for real withContext dispatch: no sleeps or
    // claim about Android's native threads. The old synchronous comparator doesn't enter it.
    private class MarkedWorker : CoroutineDispatcher() {
        var inside = false
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            check(!inside)
            inside = true
            try { block.run() } finally { inside = false }
        }
    }

    @Test fun actualBatchDecodeUsesSuppliedWorkerDispatcher() = runTest {
        val worker = MarkedWorker()
        val observed = mutableListOf<Boolean>()
        val applied = mutableListOf<String?>()
        decodePendingThumbnailBatch(
            listOf("a","b"), worker, { true },
            decode = { observed += worker.inside; it },
            onDecoded = { _, value -> applied += value },
            onDiscard = { fail("current result discarded") },
        )
        assertEquals(listOf(true,true), observed)
        assertEquals(listOf("a","b"), applied)
    }

    @Test fun oldOwnerCompletionDoesNotBindOrDecodeRemainingChips() = runTest {
        val bindings=PendingThumbnailBinding<String>()
        val ticket=bindings.begin("draft-a")!!
        val reads=mutableListOf<Int>()
        val applied=mutableListOf<Int?>()
        val discarded=mutableListOf<Int>()
        decodePendingThumbnailBatch(
            listOf(1,2,3), MarkedWorker(), { bindings.isCurrent(ticket) },
            decode = {
                reads+=it
                // Inline worker marker makes this deterministic; represents an owner
                // switch before native decode returns to the caller dispatcher.
                bindings.begin("draft-b")
                it
            },
            onDecoded={_,value->applied+=value},
            onDiscard={discarded+=it},
        )
        assertEquals(listOf(1), reads)
        assertTrue(applied.isEmpty())
        assertEquals(listOf(1), discarded)
    }

    @Test fun nullDecodeRetainsFallbackAndContinuesOtherChips() = runTest {
        val applied=mutableListOf<String?>()
        decodePendingThumbnailBatch(
            listOf(1,2), MarkedWorker(), { true },
            decode={ if (it==1) null else "good" },
            onDecoded={_,value->applied+=value},
            onDiscard={fail("unexpected discard")},
        )
        assertEquals(listOf(null,"good"), applied)
    }

    @Test fun cancelledParentNeverAppliesOrDecodesQueuedChips() = runTest {
        val reads=mutableListOf<Int>()
        val applied=mutableListOf<Int?>()
        lateinit var job: Job
        job=launch {
            decodePendingThumbnailBatch(
                listOf(1,2,3), MarkedWorker(), { true },
                decode={
                    reads+=it
                    job.cancel()
                    it
                },
                onDecoded={_,value->applied+=value},
                onDiscard={},
            )
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(1), reads)
        assertTrue(applied.isEmpty())
    }
}
