package gy.pig.spark

import kotlinx.coroutines.delay
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** The time a Lightning send's asking runs on. Tests replace it. */
internal interface AskingClock {
    /** The time on a monotonic clock, from an origin of its own. */
    fun now(): Duration

    suspend fun sleep(duration: Duration)
}

internal object SystemAskingClock : AskingClock {
    override fun now(): Duration = System.nanoTime().nanoseconds

    override suspend fun sleep(duration: Duration) {
        delay(duration)
    }
}

/**
 * How `payLightningInvoice` asks the SSP to pay from a swap the coordinator holds: again while the
 * SSP gives no answer, as the reference SDK asks since 0.17.0 (`requestLightningSendForSwap`).
 *
 * The swap is committed by the time the SSP is asked, so a failed ask does not show the payment
 * failed: the SSP may have paid and lost its answer. It answers a repeat under the same transfer id
 * with the request it already holds, which makes asking again safe. Only an error the SSP names is
 * a refusal. A failed connection, an HTTP error status, an unnamed GraphQL error, an answer without
 * a request, a refused session and the SSP's own name for an outcome it cannot read are no answer.
 *
 * The asking a send does is the coroutine context's, else [STANDARD]; tests put a faster one in
 * the context, as the Swift SDK binds a task-local.
 */
internal class LightningSendAsking(
    /** The pause before each ask after the first: six asks at most. */
    val reaskDelays: List<Duration> = listOf(500.milliseconds, 1_500.milliseconds, 4.seconds, 8.seconds, 10.seconds),
    /** No ask starts this long after the first did. An ask has its own timeout only, so one that hangs can outlast it. */
    val noNewAskAfter: Duration = 30.seconds,
    val clock: AskingClock = SystemAskingClock,
) : AbstractCoroutineContextElement(Key) {

    /**
     * Ask the SSP to pay from the swap held under [transferId] until [request] returns its answer,
     * asking again while it returns `null` or throws an error that is no answer.
     *
     * @param sspFirstSeesTransfer The SDK chose the transfer id for this call, so the SSP cannot
     *   hold a request under it from before. Only then does a refusal of the first ask show the
     *   payment was not made.
     * @throws SparkError.LightningSendRefused when the SSP refused the first ask of an id it cannot
     *   have seen; [SparkError.LightningSendIncomplete] on any other ending without an answer.
     */
    suspend fun <A : Any> ask(transferId: String, sspFirstSeesTransfer: Boolean, request: suspend (transferId: String) -> A?): A {
        val startedAt = clock.now()
        var asks = 0
        var lastFailure = "no answer"
        for (delay in listOf(Duration.ZERO) + reaskDelays) {
            if (asks > 0) {
                if (clock.now() - startedAt + delay > noNewAskAfter) break
                pause(delay, transferId) { "$asks ask(s) drew no answer, the last $lastFailure" }
            }
            asks++
            when (val asked = askOnce(transferId, request)) {
                is Asked.Answer -> return asked.value
                is Asked.NoAnswer -> lastFailure = asked.why
                is Asked.Refused -> throw refusal(transferId, asked, firstAskOfNewId = asks == 1 && sspFirstSeesTransfer, asks = asks)
            }
        }
        throw SparkError.LightningSendIncomplete(transferId = transferId, reason = "$asks ask(s) of the SSP drew no answer, the last $lastFailure")
    }

    /** The pause before another ask. One that ends early, as a cancelled one does, ends the asking. */
    private suspend fun pause(delay: Duration, transferId: String, unanswered: () -> String) {
        try {
            clock.sleep(delay)
        } catch (e: Exception) {
            throw SparkError.LightningSendIncomplete(transferId = transferId, reason = "stopped before asking the SSP again ($e): ${unanswered()}")
        }
    }

    private suspend fun <A : Any> askOnce(transferId: String, request: suspend (String) -> A?): Asked<A> = try {
        request(transferId)?.let { Asked.Answer(it) } ?: Asked.NoAnswer("an answer without a Lightning send request")
    } catch (e: Exception) {
        // Inside the send's NonCancellable context a CancellationException comes from the ask
        // itself, and is no answer like any other failure.
        refusalName(e)?.let { Asked.Refused(it, e) } ?: Asked.NoAnswer(e.toString())
    }

    private fun refusal(transferId: String, refused: Asked.Refused, firstAskOfNewId: Boolean, asks: Int): SparkError = if (firstAskOfNewId) {
        SparkError.LightningSendRefused(transferId = transferId, reason = refused.error.message ?: refused.name)
    } else {
        SparkError.LightningSendIncomplete(
            transferId = transferId,
            reason = "the SSP refused ask $asks with ${refused.name}, and may hold a request under the transfer id from before it",
        )
    }

    /** What one ask drew. */
    private sealed interface Asked<out A> {
        class Answer<A>(val value: A) : Asked<A>

        class NoAnswer(val why: String) : Asked<Nothing>

        class Refused(val name: String, val error: Exception) : Asked<Nothing>
    }

    companion object Key : CoroutineContext.Key<LightningSendAsking> {
        /** The asking a send does when its context names none. */
        val STANDARD: LightningSendAsking = LightningSendAsking()

        /** The SSP's name for an error that leaves the payment's outcome unknown to it too. */
        const val OUTCOME_UNKNOWN_ERROR_NAME: String = "SparkLightningSendOutcomeUnknownException"

        /**
         * The SSP's name for the refusal [error] carries, or `null` when it is no answer: anything
         * but a GraphQL error the SSP named, and the name for an outcome it cannot read.
         */
        fun refusalName(error: Throwable): String? = (error as? SspGraphQLError)?.name?.takeIf { it != OUTCOME_UNKNOWN_ERROR_NAME }
    }
}
