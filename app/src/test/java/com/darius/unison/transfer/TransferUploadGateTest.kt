package com.darius.unison.transfer

import com.darius.unison.model.PeerId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransferUploadGateTest {
    @Test
    fun differentPeersUploadTogetherUpToTheTotalCapacity() = runTest {
        val gate = TransferUploadGate(maxConcurrentUploads = 2)
        val release = CompletableDeferred<Unit>()
        val uploads =
            listOf("peer-a", "peer-b").map { peer ->
                async { gate.tryWithPermit(PeerId(peer)) { release.await() } }
            }
        runCurrent()

        assertFalse(
            "a third peer exceeds the total",
            gate.tryWithPermit(PeerId("peer-c")) { error("must not run") },
        )

        release.complete(Unit)
        assertEquals(listOf(true, true), uploads.awaitAll())
    }

    @Test
    fun aBusyDestinationIsRejectedWithoutWaiting() = runTest {
        val gate = TransferUploadGate(maxConcurrentUploads = 2)
        val release = CompletableDeferred<Unit>()
        val first = async { gate.tryWithPermit(PeerId("peer-a")) { release.await() } }
        runCurrent()

        assertFalse(gate.tryWithPermit(PeerId("peer-a")) { error("must not run") })

        release.complete(Unit)
        assertTrue(first.await())
    }

    @Test
    fun aFailedUploadReturnsItsCapacity() = runTest {
        val gate = TransferUploadGate(maxConcurrentUploads = 1)

        val failure = runCatching {
            gate.tryWithPermit(PeerId("peer-a")) { error("socket closed") }
        }

        assertEquals("socket closed", failure.exceptionOrNull()?.message)
        assertTrue(gate.tryWithPermit(PeerId("peer-b")) {})
    }
}
