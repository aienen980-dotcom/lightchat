package com.lightchat.app.ui.chat

import org.junit.Assert.*
import org.junit.Test

/** Pure synthetic long-stream work counts, not a device FPS or provider timing claim. */
class StreamWorkCadenceTest {
    @Test fun unchangedReasoningAndAnswerSnapshotsReuseExactImmutableStrings() {
        val reasoning=StreamTextBuffer(trackPlain=true)
        val answer=StreamTextBuffer()
        reasoning.append("思考 ".repeat(2000))
        answer.append("answer")
        val first=reasoning.toString()
        val firstAnswer=answer.toString()
        repeat(100) {
            assertSame(first,reasoning.toString())
            assertSame(firstAnswer,answer.toString())
        }
        answer.append(" continued")
        assertSame(first,reasoning.toString())
        assertEquals("answer continued",answer.toString())
        assertNotSame(firstAnswer,answer.toString())
    }

    @Test fun plainHintScansOnlyAppendProofAndInvalidatesOnAnyPartialMarkerOrReset() {
        val plain=StreamTextBuffer(trackPlain=true)
        plain.append("a")
        plain.append("思考")
        assertEquals(3,plain.plainLength)
        assertEquals(plain.toString().length,plain.plainLength)
        plain.append("<")
        assertNull(plain.plainLength)
        plain.append("tool")
        assertNull(plain.plainLength)
        val other=StreamTextBuffer(trackPlain=true)
        other.append("valid")
        assertEquals(5,other.plainLength)
        other.setLength(0)
        other.append("fresh")
        assertNull(other.plainLength)
        assertEquals("fresh",other.toString())
        assertNull(plain.plainLength)
    }

    @Test fun sameLengthClearThenAppendNeverReturnsStaleSnapshot() {
        val buffer=StreamTextBuffer()
        buffer.append("old secret")
        val old=buffer.toString()
        buffer.setLength(0)
        assertEquals("",buffer.toString())
        buffer.append("new result")
        assertEquals(old.length,buffer.length)
        assertEquals("new result",buffer.toString())
        assertNotSame(old,buffer.toString())
        assertEquals("result",buffer.substring(4))
    }

    @Test fun continuousTenThousandChunksDoNotStarveDurableCheckpoints() {
        val work=StreamWorkCadence()
        val text=StreamTextBuffer(trackPlain=true)
        val expected=StringBuilder()
        val checkpoints=ArrayList<Long>()
        var publishes=0
        var lastCheckpointText=""
        repeat(10000) { index ->
            val now=10_000L+index
            val delta="思$index:"
            text.append(delta)
            expected.append(delta)
            work.markBodyChanged(durable=true)
            val tick=work.next(now,visible=true,writerActive=false,characters=text.length.toLong())
            if(tick.publish) { work.published(now); publishes++ }
            if(tick.checkpoint) {
                val revision=work.beginCheckpoint(now)
                assertNotNull(revision)
                lastCheckpointText=text.toString()
                work.checkpointCompleted(requireNotNull(revision),success=true)
                checkpoints+=now
            }
        }
        assertEquals(expected.toString(),text.toString())
        assertTrue("continuous publication must not starve durable work",checkpoints.size>=8)
        assertTrue(checkpoints.size<=41)
        assertTrue(checkpoints.zipWithNext().all { (a,b) -> b-a<=1000L })
        assertTrue(expected.toString().startsWith(lastCheckpointText))
        assertTrue(publishes in 1..313)
        // Terminal is not cadence-limited: the exact full text is still available.
        work.close()
        assertEquals(expected.toString(),text.toString())
        val closed=work.next(30_000,visible=true,writerActive=false,characters=text.length.toLong())
        assertFalse(closed.publish)
        assertFalse(closed.checkpoint)
    }

    @Test fun checkpointDueEvenWhenRecentUiPublishIsNotDueYet() {
        val work=StreamWorkCadence()
        work.markBodyChanged(true)
        val start=work.next(10000,true,false,5)
        assertTrue(start.publish)
        assertTrue(start.checkpoint)
        work.published(10000)
        work.checkpointCompleted(requireNotNull(work.beginCheckpoint(10000)),true)
        work.markBodyChanged(true)
        work.published(10249)
        val due=work.next(10250,true,false,6)
        assertFalse(due.publish)
        assertTrue(due.checkpoint)
    }

    @Test fun hiddenOwnerDoesNotPublishVisibleConversationButStillCheckpoints() {
        val first=StreamWorkCadence()
        val second=StreamWorkCadence()
        first.markBodyChanged(true)
        second.markBodyChanged(true)
        val visible=first.next(10000,true,false,200)
        val hidden=second.next(10000,false,false,200)
        assertTrue(visible.publish)
        assertTrue(visible.checkpoint)
        assertFalse(hidden.publish)
        assertTrue(hidden.checkpoint)
        first.published(10000)
        first.checkpointCompleted(requireNotNull(first.beginCheckpoint(10000)),true)
        second.checkpointCompleted(requireNotNull(second.beginCheckpoint(10000)),true)
        // Changing which owner is displayed never makes the other holder's work visible.
        first.markBodyChanged(true)
        second.markBodyChanged(true)
        assertFalse(first.next(11000,false,false,250).publish)
        assertTrue(second.next(11000,true,false,300).publish)
    }

    @Test fun largeBodiesUseBoundedLessFrequentPublicationAndCheckpoint() {
        val work=StreamWorkCadence()
        val size=600_000L
        work.markBodyChanged(true)
        val initial=work.next(10000,true,false,size)
        assertTrue(initial.publish)
        assertTrue(initial.checkpoint)
        work.published(10000)
        work.checkpointCompleted(requireNotNull(work.beginCheckpoint(10000)),true)
        work.markBodyChanged(true)
        val short=work.next(10032,true,false,size)
        assertFalse(short.publish)
        assertFalse(short.checkpoint)
        assertTrue(work.next(10150,true,false,size).publish)
        work.published(10150)
        assertFalse(work.next(10250,true,false,size).checkpoint)
        assertTrue(work.next(12000,true,false,size).checkpoint)
    }

    @Test fun slowCheckpointNeverClearsLaterDirtyRevisionAndUiStillPublishes() {
        val work=StreamWorkCadence()
        work.markBodyChanged(true)
        work.published(10000)
        val first=requireNotNull(work.beginCheckpoint(10000))
        work.markBodyChanged(true)
        val wait=work.next(10500,true,true,100)
        assertTrue(wait.publish)
        assertFalse(wait.checkpoint)
        work.published(10500)
        work.checkpointCompleted(first,success=true)
        val newer=work.next(10501,true,false,120)
        assertTrue(newer.checkpoint)
        val second=requireNotNull(work.beginCheckpoint(10501))
        assertTrue(second>first)
        work.checkpointCompleted(second,success=true)
        assertFalse(work.next(11000,true,false,120).checkpoint)
    }

    @Test fun failedCheckpointRetriesOnceWithoutSpinningAndNewDeltaRecovers() {
        val work=StreamWorkCadence()
        work.markBodyChanged(true)
        work.published(10000)
        val rev=requireNotNull(work.beginCheckpoint(10000))
        work.checkpointCompleted(rev,success=false)
        assertFalse(work.next(10001,true,false,100).checkpoint)
        assertTrue(work.next(10250,true,false,100).checkpoint)
        assertEquals(rev,work.beginCheckpoint(10250))
        work.checkpointCompleted(rev,success=false)
        assertFalse(work.next(11000,true,false,100).checkpoint)
        work.markBodyChanged(true)
        work.published(11000)
        assertTrue(work.next(11000,true,false,101).checkpoint)
    }

    @Test fun backgroundStopForcesLatestPendingBodyWithoutDuplicateSameInFlight() {
        val work=StreamWorkCadence()
        work.markBodyChanged(true)
        work.published(10000)
        work.checkpointCompleted(requireNotNull(work.beginCheckpoint(10000)),true)
        work.markBodyChanged(true)
        work.requestCheckpointNow()
        assertTrue(work.next(10001,false,false,600_000).checkpoint)
        val latest=requireNotNull(work.beginCheckpoint(10001))
        work.requestCheckpointNow()
        assertFalse(work.next(10002,false,true,600_000).checkpoint)
        work.checkpointCompleted(latest,true)
        assertFalse(work.next(10003,false,false,600_000).checkpoint)
    }

    @Test fun tempOrPresentationOnlyNeverCreatesDurableWork() {
        val work=StreamWorkCadence()
        work.markBodyChanged(false)
        work.markPresentationChanged()
        work.requestCheckpointNow()
        val tick=work.next(10000,true,false,200)
        assertTrue(tick.publish)
        assertFalse(tick.checkpoint)
        work.published(10000)
        assertFalse(work.next(20000,false,false,200).checkpoint)
    }
}
