package com.kitsunescan.engine.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatchNotificationsTest {
    private fun tick(page: Int, done: Int) = BatchLiveProgress(
        "job", "doc", "item$page", page, page, 2, page - 1, 0, done, 10, BatchStage.INFERRING
    )

    @Test fun newestFractionOnlyAndPageChangeResetsTimer() = runTest {
        val sent = mutableListOf<Int>()
        val ticker = BatchNotificationTicker(this) { sent.add(it.notificationValue) }
        ticker.offer(tick(1, 0))
        ticker.offer(tick(1, 1))
        advanceTimeBy(499)
        ticker.offer(tick(1, 5))
        assertEquals(listOf(0), sent)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(0, 2500), sent)
        advanceTimeBy(501)
        assertEquals(2, sent.size)
        ticker.offer(tick(1, 9))
        ticker.offer(tick(2, 0))
        runCurrent()
        assertEquals(listOf(0, 2500, 5000), sent)
        ticker.offer(tick(2, 2))
        advanceTimeBy(499)
        runCurrent()
        assertEquals(3, sent.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(6000, sent.last())
        ticker.offer(tick(2, 10))
        ticker.close()
        advanceTimeBy(1000)
        assertEquals(4, sent.size)
    }

    @Test fun delayedPublisherCannotBlockPageChangesOrReplayObsoletePages() = runTest {
        val sent = mutableListOf<Int>()
        val ticker = BatchNotificationTicker(this) { sent.add(it.currentIndex) }
        ticker.offer(tick(1, 0))
        ticker.offer(tick(2, 0))
        assertEquals(emptyList<Int>(), sent)
        runCurrent()
        assertEquals(listOf(2), sent)
        ticker.close()
    }

    @Test fun visibleResultsAndEarlyAcknowledgementSuppressOnlyTheirOwnAttempt() {
        val gate = BatchResultGate()
        val posted = mutableListOf<String>()
        fun finish(id: String) = gate.finish(id) { posted.add(id) }
        gate.begin("a")
        gate.enter("a")
        gate.begin("b")
        finish("a")
        gate.leave("a")
        finish("b")
        finish("b")
        assertEquals(listOf("b"), posted)
        gate.begin("a")
        gate.acknowledge("a") { posted.remove("a") }
        finish("a")
        assertEquals(listOf("b"), posted)
        gate.begin("a")
        gate.enter("a")
        gate.leave("a")
        finish("a")
        gate.acknowledge("b") { posted.remove("b") }
        assertEquals(listOf("a"), posted)
    }
}
