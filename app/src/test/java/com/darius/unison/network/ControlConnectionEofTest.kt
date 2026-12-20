package com.darius.unison.network

import com.darius.unison.model.PeerEndpoint
import com.darius.unison.model.PeerId
import com.darius.unison.protocol.Envelope
import com.darius.unison.util.DiagnosticLog
import com.darius.unison.util.MonotonicClock
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotNull
import org.junit.Test

class ControlConnectionEofTest {
    @Test
    fun cleanEndOfStreamClosesAndNotifies() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val logFile = File.createTempFile("unison-control-eof", ".ndjson")
        val diagnosticLog = DiagnosticLog(logFile, MonotonicClock(System::nanoTime))
        val closed = CompletableDeferred<Throwable?>()
        val connection =
            ControlConnection(
                peerId = PeerId("peer-eof"),
                endpoint =
                    PeerEndpoint(
                        peerId = PeerId("peer-eof"),
                        displayName = "Peer",
                        hostAddress = "192.168.1.20",
                        port = 4321,
                        appVersion = "test",
                    ),
                channel = EofEnvelopeChannel,
                parentScope = scope,
                dispatcher = Dispatchers.Default,
                clock = MonotonicClock(System::nanoTime),
                log = diagnosticLog,
                onEnvelope = { _, _ -> },
                onClosed = { _, cause -> closed.complete(cause) },
            )
        try {
            connection.start()
            val cause = withTimeout(2_000) { closed.await() }
            assertNotNull(cause)
        } finally {
            connection.closeSilently()
            scope.cancel()
            diagnosticLog.close()
            logFile.delete()
        }
    }

    private object EofEnvelopeChannel : EnvelopeChannel {
        override val remoteHostAddress: String = "192.168.1.20"

        override suspend fun receive(): Envelope? = null

        override suspend fun send(envelope: Envelope) = Unit

        override fun close(cause: Throwable?) = Unit
    }
}
