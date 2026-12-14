package gy.pig.spark

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

/**
 * The part of a lightning send that runs after the coordinator may hold the leaves: the SSP step
 * must surface the transfer id however it ends, even when the caller is cancelled (Kotlin only:
 * the swap and the SSP step, its asking included, run under `NonCancellable`). Resuming is covered
 * by `LightningResumeTests`, the asking itself by `LightningSendAskingTests`.
 */
class LightningSendTests {

    private val transferId = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"
    private val invoice = Bolt11InvoiceTests.COFFEE_2500U
    private val sendResponse = JSONObject(
        """{"request_lightning_send":{"request":{"id":"LightningSendRequest:1","encoded_invoice":"$invoice","status":"CREATED"}}}""",
    )

    // ── completeLightningSend ───────────────────────────────────────────────

    @Test
    fun aSuccessfulSspStepReturnsTheRequestId() = runBlocking {
        assertEquals("LightningSendRequest:1", completeLightningSend(transferId, invoice, sspFirstSeesTransfer = true) { sendResponse })
    }

    /** The [SparkError.LightningSendIncomplete] [block] throws; any other outcome fails the test. */
    private suspend fun incomplete(block: suspend () -> Unit): SparkError.LightningSendIncomplete {
        try {
            block()
        } catch (e: SparkError.LightningSendIncomplete) {
            return e
        }
        throw AssertionError("expected LightningSendIncomplete")
    }

    @Test
    fun anSspFailureOrAnswerWithoutIdSurfacesTheTransferIdOnceTheAskingEnds() = runBlocking(IMMEDIATE_ASKING) {
        for (request in listOf<suspend (String) -> JSONObject>(
            { throw SparkError.GraphqlError("HTTP 502") },
            { throw IOException("connection reset") },
            { throw CancellationException("request aborted") },
            { JSONObject("""{"request_lightning_send":{"request":{}}}""") },
            { JSONObject("{}") },
        )) {
            var asks = 0
            val error = incomplete {
                completeLightningSend(transferId, invoice, sspFirstSeesTransfer = true) {
                    asks++
                    request(it)
                }
            }
            assertEquals(transferId, error.transferId)
            assertEquals(6, asks)
        }
    }

    @Test
    fun cancellingTheCallerDoesNotAbandonTheSspStepOrLoseTheTransferId() = runBlocking(IMMEDIATE_ASKING) {
        supervisorScope {
            val sspCalled = CompletableDeferred<Unit>()
            var sspFinished = false
            val send = async {
                completeLightningSend(transferId, invoice, sspFirstSeesTransfer = true) {
                    sspCalled.complete(Unit)
                    delay(200)
                    sspFinished = true
                    throw SparkError.GraphqlError("HTTP 503")
                }
            }
            sspCalled.await()
            send.cancel()
            // The request still ran to the end, and its failure (with the id) is what the caller
            // sees, not a bare CancellationException.
            assertEquals(transferId, incomplete { send.await() }.transferId)
            assertTrue(sspFinished)
        }
    }

    @Test
    fun aCancelledCallerStillLetsASuccessfulSspStepFinish() = runBlocking {
        supervisorScope {
            val sspCalled = CompletableDeferred<Unit>()
            var sspFinished = false
            val send = async {
                completeLightningSend(transferId, invoice, sspFirstSeesTransfer = true) {
                    sspCalled.complete(Unit)
                    delay(200)
                    sspFinished = true
                    sendResponse
                }
            }
            sspCalled.await()
            send.cancel()
            try {
                send.await()
                fail("a cancelled coroutine completes as cancelled")
            } catch (_: CancellationException) {
            }
            assertTrue(sspFinished)
        }
    }

    @Test
    fun aCallerCancelledWhileTheSdkWaitsToAskAgainStillHasTheSspAsked() = runBlocking {
        val pausing = LightningSendAsking(reaskDelays = List(5) { 200.milliseconds })
        withContext(pausing) {
            supervisorScope {
                val firstAsk = CompletableDeferred<Unit>()
                val asked = mutableListOf<String>()
                val send = async {
                    completeLightningSend(transferId, invoice, sspFirstSeesTransfer = true) { id ->
                        asked.add(id)
                        if (asked.size == 1) {
                            firstAsk.complete(Unit)
                            throw IOException("connection reset")
                        }
                        sendResponse
                    }
                }
                firstAsk.await()
                // Cancelled during the pause: the send's NonCancellable context keeps the asking
                // going, unlike the Swift SDK, whose asking stops with the task.
                send.cancel()
                try {
                    send.await()
                    fail("a cancelled coroutine completes as cancelled")
                } catch (_: CancellationException) {
                }
                assertEquals(listOf(transferId, transferId), asked)
            }
        }
    }
}
