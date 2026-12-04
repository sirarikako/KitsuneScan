package com.kitsunescan.engine.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Test-only mock; never available as a production restoration provider. */
private class MockEngine(private val fail: Boolean = false) : RestorationEngine {
    var released = false
    override fun process(request: RestorationRequest): Flow<RestorationEvent> = flow {
        check(!released)
        emit(RestorationEvent.Preparing)
        emit(RestorationEvent.LoadingModel)
        for (i in 1..3) {
            delay(10)
            emit(RestorationEvent.Progress(i, 3))
        }
        if (fail) emit(RestorationEvent.Failed("mock failure"))
        else {
            emit(RestorationEvent.Saving)
            emit(RestorationEvent.Completed(RestorationResult(
                request.jobId, request.geometryRevisionId, request.outputTargetId, true)))
        }
    }
    override suspend fun release() { released = true }
}

class MockRestorationEngineTest {
    private val request = RestorationRequest("job", "page", "geometry", "source",
        ModelReference("mock", "1", "test"), RestorationConfig("mock", "{}"), "staged-output")

    @Test fun resultKeepsInputGeometry() = runTest {
        val engine = MockEngine()
        val events = engine.process(request).toList()
        assertEquals("geometry", (events.last() as RestorationEvent.Completed).result.geometryRevisionId)
        assertEquals(3, events.filterIsInstance<RestorationEvent.Progress>().size)
        engine.release()
        assertTrue(engine.released)
    }

    @Test fun failureDoesNotEmitCompleted() = runTest {
        val events = MockEngine(true).process(request).toList()
        assertTrue(events.last() is RestorationEvent.Failed)
        assertFalse(events.any { it is RestorationEvent.Completed })
    }

    @Test fun stoppedCollectionDoesNotEmitCompleted() = runTest {
        val events = MockEngine().process(request).take(3).toList()
        assertFalse(events.any { it is RestorationEvent.Completed })
    }
}
