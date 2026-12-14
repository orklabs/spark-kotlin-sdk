package gy.pig.spark

import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A clock that moves only when slept on or told to. */
internal class ManualAskingClock : AskingClock {
    private var elapsed = Duration.ZERO
    private val pauses = mutableListOf<Duration>()

    @Synchronized
    override fun now(): Duration = elapsed

    override suspend fun sleep(duration: Duration) = record(duration)

    @Synchronized
    private fun record(duration: Duration) {
        pauses.add(duration)
        elapsed += duration
    }

    @Synchronized
    fun advance(by: Duration) {
        elapsed += by
    }

    /** Every pause slept, in order. */
    val slept: List<Duration> @Synchronized get() = pauses.toList()
}

/** The clock of a cancelled coroutine: every pause throws. */
internal object CancelledAskingClock : AskingClock {
    override fun now(): Duration = System.nanoTime().nanoseconds

    override suspend fun sleep(duration: Duration): Unit = throw CancellationException("cancelled")
}

private fun Result<String>.refusedSend(): SparkError.LightningSendRefused =
    exceptionOrNull() as? SparkError.LightningSendRefused ?: throw AssertionError("expected LightningSendRefused, got $this")

private fun Result<String>.incompleteSend(): SparkError.LightningSendIncomplete =
    exceptionOrNull() as? SparkError.LightningSendIncomplete ?: throw AssertionError("expected LightningSendIncomplete, got $this")

/**
 * The asking itself, on a clock the tests move: the reference SDK's `lightning-send-unanswered`
 * cases (0.17.0), with scripted asks in place of the SSP.
 */
class LightningSendAskingTests {
    private val transferId = LightningResumeTests.TRANSFER_ID
    private val refusal = SspGraphQLError("refused", "InvalidInputException")

    /** What one scripted ask does. */
    private sealed interface Ask {
        data object Answer : Ask

        data object NoAnswer : Ask

        data class Fail(val error: Exception) : Ask

        /** The ask, after the clock moved on by [duration]. */
        data class After(val duration: Duration, val ask: Ask) : Ask
    }

    private class Run(val outcome: Result<String>, val asked: List<String>)

    /** The asking against [script], one entry an ask and the last one repeating. */
    private suspend fun ask(script: List<Ask>, sspFirstSeesTransfer: Boolean = true, clock: AskingClock = ManualAskingClock()): Run {
        val asking = LightningSendAsking(clock = clock)
        val asked = mutableListOf<String>()
        val outcome = runCatching {
            asking.ask(transferId, sspFirstSeesTransfer) { id ->
                val step = script[minOf(asked.size, script.size - 1)]
                asked.add(id)
                perform(step, clock)
            }
        }
        return Run(outcome, asked)
    }

    private fun perform(step: Ask, clock: AskingClock): String? = when (step) {
        Ask.Answer -> "request"
        Ask.NoAnswer -> null
        is Ask.Fail -> throw step.error
        is Ask.After -> {
            (clock as? ManualAskingClock)?.advance(step.duration)
            perform(step.ask, clock)
        }
    }

    @Test
    fun anAskThatDrewNoAnswerIsAskedAgainUnderTheSameTransferIdAndTheAnswerReturned() = runBlocking {
        val unanswered = listOf(
            "an answer without a request" to Ask.NoAnswer,
            "an unnamed GraphQL error" to Ask.Fail(SspGraphQLError("Something went wrong.", null)),
            "the SSP's name for an unknown outcome" to Ask.Fail(SspGraphQLError("unknown", LightningSendAsking.OUTCOME_UNKNOWN_ERROR_NAME)),
            "an HTTP error status" to Ask.Fail(SparkError.GraphqlError("HTTP 500")),
            "a lost connection" to Ask.Fail(SocketException("Connection reset")),
            "a failed sign-in" to Ask.Fail(SparkError.AuthenticationFailed("Invalid challenge response")),
        )
        for ((label, first) in unanswered) {
            val clock = ManualAskingClock()
            val run = ask(listOf(first, Ask.Answer), clock = clock)
            assertEquals(label, "request", run.outcome.getOrNull())
            assertEquals(label, listOf(transferId, transferId), run.asked)
            assertEquals(label, listOf(500.milliseconds), clock.slept)
        }
    }

    @Test
    fun aRefusalOfTheFirstAskOfAnIdTheSdkChoseReportsThePaymentRefusedAfterOneAsk() = runBlocking {
        val run = ask(listOf(Ask.Fail(refusal), Ask.Answer))
        val refused = run.outcome.refusedSend()
        assertEquals(transferId, refused.transferId)
        assertTrue(refused.reason, refused.reason.contains("InvalidInputException"))
        assertEquals(1, run.asked.size)
    }

    @Test
    fun aRefusalOfACallersIdOrAfterAnAskThatDrewNoAnswerLeavesTheOutcomeUnknown() = runBlocking {
        // The SSP may hold a request under the caller's id from an earlier payment.
        val callers = ask(listOf(Ask.Fail(refusal), Ask.Answer), sspFirstSeesTransfer = false)
        val incomplete = callers.outcome.incompleteSend()
        assertEquals(transferId, incomplete.transferId)
        assertTrue(incomplete.reason, incomplete.reason.contains("InvalidInputException"))
        assertEquals(1, callers.asked.size)
        // The unanswered ask may have gone through.
        val late = ask(listOf(Ask.NoAnswer, Ask.Fail(refusal), Ask.Answer))
        late.outcome.incompleteSend()
        assertEquals(2, late.asked.size)
    }

    @Test
    fun anSspThatNeverAnswersIsAskedSixTimesWithTheReferenceSdksPausesThenTheOutcomeIsUnknown() = runBlocking {
        val clock = ManualAskingClock()
        val run = ask(listOf(Ask.Fail(SocketException("Connection reset"))), clock = clock)
        val incomplete = run.outcome.incompleteSend()
        assertTrue(incomplete.reason, incomplete.reason.contains("6 ask(s)"))
        assertEquals(List(6) { transferId }, run.asked)
        assertEquals(listOf(500.milliseconds, 1_500.milliseconds, 4.seconds, 8.seconds, 10.seconds), clock.slept)
    }

    @Test
    fun noAskStarts30SecondsAfterTheFirstA40SecondAskIsTheOnlyOneAndAsksOf5SecondsFitFour() = runBlocking {
        val slowClock = ManualAskingClock()
        val slow = ask(listOf(Ask.After(40.seconds, Ask.NoAnswer)), clock = slowClock)
        slow.outcome.incompleteSend()
        assertEquals(1, slow.asked.size)
        assertEquals(emptyList<Duration>(), slowClock.slept)

        val clock = ManualAskingClock()
        val run = ask(listOf(Ask.After(5.seconds, Ask.NoAnswer)), clock = clock)
        run.outcome.incompleteSend()
        assertEquals(4, run.asked.size)
        assertEquals(listOf(500.milliseconds, 1_500.milliseconds, 4.seconds), clock.slept)
    }

    @Test
    fun anAskingWhosePauseIsCutShortReportsTheOutcomeUnknownAtOnce() = runBlocking {
        val run = ask(listOf(Ask.NoAnswer), clock = CancelledAskingClock)
        val incomplete = run.outcome.incompleteSend()
        assertTrue(incomplete.reason, incomplete.reason.contains("stopped"))
        assertEquals(1, run.asked.size)
    }

    @Test
    fun onlyAGraphqlErrorTheSspNamedIsARefusalAndNotItsNameForAnUnknownOutcome() {
        assertEquals("InvalidInputException", LightningSendAsking.refusalName(refusal))
        assertNull(LightningSendAsking.refusalName(SspGraphQLError("x", null)))
        assertNull(LightningSendAsking.refusalName(SspGraphQLError("x", LightningSendAsking.OUTCOME_UNKNOWN_ERROR_NAME)))
        assertNull(LightningSendAsking.refusalName(SparkError.GraphqlError("refused")))
        assertNull(LightningSendAsking.refusalName(IOException("bad server response")))
    }
}

/** One delivery of a call to a stub SSP. */
class SspSingleDeliveryTests {
    /** How one delivery went: the error it ended with, the sessions dropped, the calls the stub got. */
    private class Delivery(val error: Throwable?, val dropped: Int, val calls: Int)

    private suspend fun deliver(reply: StubSsp.Reply): Delivery {
        val ssp = StubSsp(listOf(reply, StubSsp.Reply.Empty))
        var dropped = 0
        val client = SspGraphQLClient(
            httpClient = ssp.client,
            sspURL = ssp.url,
            getToken = { "token" },
            invalidateToken = { _ -> dropped++ },
            allowsPlaintext = true,
        )
        val error = runCatching {
            client.executeOnce(GraphQLMutations.REQUEST_LIGHTNING_SEND, mapOf("user_outbound_transfer_external_id" to "t"))
        }.exceptionOrNull()
        return Delivery(error, dropped, ssp.askedTransferIds.size)
    }

    @Test
    fun anHttp502OrALostConnectionIsNotSentAgainTheSspMayHaveRunTheCall() = runBlocking {
        for (reply in listOf(StubSsp.Reply.HttpStatus(502), StubSsp.Reply.HttpStatus(503), StubSsp.Reply.ConnectionLost)) {
            val delivery = deliver(reply)
            val error = delivery.error ?: throw AssertionError("$reply was taken for an answer")
            assertNull("$reply", LightningSendAsking.refusalName(error))
            assertEquals("$reply", 1, delivery.calls)
            assertEquals("$reply", 0, delivery.dropped)
        }
    }

    @Test
    fun aGraphqlErrorKeepsTheNameTheSspGaveItsFirstError() = runBlocking {
        val named = deliver(StubSsp.Reply.GraphQLError("refused", "InvalidInputException")).error as? SspGraphQLError
        assertEquals("InvalidInputException", named?.name)
        assertEquals("refused", named?.messages)
        val unnamed = deliver(StubSsp.Reply.GraphQLError("Something went wrong.", null)).error
        assertTrue("$unnamed", unnamed is SspGraphQLError && unnamed.name == null)
    }

    @Test
    fun aRefusedSessionIsDroppedAndTheCallNotSentAgainAndIsNoRefusalWhateverItsName() = runBlocking {
        val replies = listOf(
            StubSsp.Reply.HttpStatus(401),
            StubSsp.Reply.HttpStatus(403),
            StubSsp.Reply.GraphQLError("Unauthorized", "SparkUnauthorizedException"),
        )
        for (reply in replies) {
            val delivery = deliver(reply)
            assertTrue("$reply: ${delivery.error}", delivery.error is SparkError)
            assertEquals("$reply", 1, delivery.dropped)
            assertEquals("$reply", 1, delivery.calls)
        }
    }
}

/**
 * A wallet's Lightning send request against a stub SSP: the reference SDK's
 * `lightning-send-unanswered` cases (0.17.0), from the swap the coordinator holds onwards.
 */
class LightningSendStubSspTests {
    private val transferId = LightningResumeTests.TRANSFER_ID
    private val refusal = StubSsp.Reply.GraphQLError("refused", "InvalidInputException")

    /** How a request went: how it ended, the transfer id of every ask, and the sign-ins. */
    private class Run(val outcome: Result<String>, val asked: List<String>, val signIns: Int)

    /** A wallet's request for the regtest invoice's payment, against a stub answering [replies]. */
    private suspend fun requestSend(replies: List<StubSsp.Reply>, sspFirstSeesTransfer: Boolean = true, refusedSignIns: Int = 0): Run {
        val ssp = StubSsp(replies, refusedSignIns)
        // The operator is never called.
        val config = fakeOperatorConfig(port = 1).copy(sspURL = ssp.url)
        val wallet = SparkWallet.fromSigner(config, SparkSigner.fromMnemonic(FAKE_WALLET_MNEMONIC, account = 0), ssp.client)
        val payment = LightningPayment(LightningResumeTests.regtestInvoice(), maxFeeSats = 5, amountSats = null, network = SparkNetwork.REGTEST)
        val outcome = try {
            runCatching { withContext(IMMEDIATE_ASKING) { wallet.requestLightningSend(payment, transferId, sspFirstSeesTransfer) } }
        } finally {
            wallet.close()
        }
        return Run(outcome, ssp.askedTransferIds, ssp.signIns)
    }

    @Test
    fun asksAgainAfterAnSspFailureThatIsNoAnswerAndReturnsTheRequestTheSspHolds() = runBlocking {
        val held = StubSsp.Reply.Held(LightningResumeTests.regtestInvoice())
        val unanswered = listOf(
            "an internal SSP error" to StubSsp.Reply.GraphQLError("Something went wrong.", null),
            "an HTTP error status" to StubSsp.Reply.HttpStatus(500),
            "an empty answer" to StubSsp.Reply.Empty,
            "the SSP saying it cannot read the outcome" to StubSsp.Reply.GraphQLError("unknown", LightningSendAsking.OUTCOME_UNKNOWN_ERROR_NAME),
            "a lost connection" to StubSsp.Reply.ConnectionLost,
        )
        for ((label, first) in unanswered) {
            val run = requestSend(listOf(first, held))
            assertEquals(label, "request", run.outcome.getOrNull())
            assertEquals(label, listOf(transferId, transferId), run.asked)
        }
    }

    @Test
    fun eachAskIsSentOnceA502IsNotSentAgainSoARefusalAfterItLeavesTheOutcomeUnknown() = runBlocking {
        val run = requestSend(listOf(StubSsp.Reply.HttpStatus(502), refusal))
        run.outcome.incompleteSend()
        assertEquals(2, run.asked.size)
    }

    @Test
    fun asksAgainUnderANewSessionWhenTheSspRefusedOneOrWhenSigningInFailed() = runBlocking {
        val held = StubSsp.Reply.Held(LightningResumeTests.regtestInvoice())
        val expired = requestSend(listOf(StubSsp.Reply.HttpStatus(401), held))
        assertEquals("request", expired.outcome.getOrNull())
        assertEquals(2, expired.asked.size)
        assertEquals(2, expired.signIns)
        // The SSP names the failed sign-in, which says nothing about the payment.
        val failed = requestSend(listOf(held), refusedSignIns = 1)
        assertEquals("request", failed.outcome.getOrNull())
        assertEquals(1, failed.asked.size)
        assertEquals(2, failed.signIns)
    }

    @Test
    fun aRefusalUnderAnIdTheSdkChoseIsTheSspNotPayingUnderTheCallersIdOrLateItIsUnknown() = runBlocking {
        val chosen = requestSend(listOf(refusal))
        val refused = chosen.outcome.refusedSend()
        assertEquals(transferId, refused.transferId)
        assertTrue(refused.reason, refused.reason.contains("InvalidInputException"))
        assertEquals(1, chosen.asked.size)

        val callers = requestSend(listOf(refusal), sspFirstSeesTransfer = false)
        assertEquals(transferId, callers.outcome.incompleteSend().transferId)
        assertEquals(1, callers.asked.size)

        val late = StubSsp.Reply.GraphQLError("exists", "SparkRequestAlreadyExistException")
        val afterUnanswered = requestSend(listOf(StubSsp.Reply.HttpStatus(500), late))
        afterUnanswered.outcome.incompleteSend()
        assertEquals(2, afterUnanswered.asked.size)
    }

    @Test
    fun anSspThatKeepsFailingToAnswerIsAskedSixTimesThenTheOutcomeIsUnknown() = runBlocking {
        val run = requestSend(listOf(StubSsp.Reply.ConnectionLost))
        assertEquals(transferId, run.outcome.incompleteSend().transferId)
        assertEquals(List(6) { transferId }, run.asked)
    }

    @Test
    fun theRequestTheSspHoldsMustBeASendOfThisInvoiceThatItDoesNotReportUnpaidAndIsNotAskedForAgain() = runBlocking {
        val invoice = LightningResumeTests.regtestInvoice()
        val other = requestSend(listOf(StubSsp.Reply.Held(Bolt11InvoiceTests.COFFEE_2500U)))
        assertTrue(other.outcome.incompleteSend().reason.contains("another invoice"))
        assertEquals(1, other.asked.size)
        val failed = requestSend(listOf(StubSsp.Reply.Held(invoice, status = "LIGHTNING_PAYMENT_FAILED")))
        assertTrue(failed.outcome.incompleteSend().reason.contains("not paid"))
        assertEquals(1, failed.asked.size)
    }
}

/** Resuming a held Lightning send against a fake operator and a stub SSP. */
class LightningResumeStubSspTests {
    private val transferId = LightningResumeTests.TRANSFER_ID

    /** How a resume went: how it ended, the transfer id of every ask, and the operator's calls. */
    private class Run(val outcome: Result<String>, val asked: List<String>, val methods: List<String>)

    /**
     * Pays the regtest invoice under [transferId], which the operator holds a swap under, against
     * a stub answering [replies]; the operator's lookup fails if [lookupFails].
     */
    private suspend fun resume(replies: List<StubSsp.Reply>, lookupFails: Boolean = false): Run {
        val state = FakeOperatorState { false }
        val invoice = LightningResumeTests.regtestInvoice()
        val paymentHash = Bolt11Invoice.decode(invoice).paymentHash
        val ssp = StubSsp(replies)
        val outcome = withFakeOperator(state, ssp = ssp) { wallet ->
            state.hold(LightningResumeTests.heldSend(wallet.signer.identityPublicKey, wallet.config.sspIdentityPublicKey, paymentHash, totalValue = 250_002))
            if (lookupFails) state.htlcQueryError = Status.FAILED_PRECONDITION.withDescription("lookup failed")
            runCatching { wallet.payLightningInvoice(paymentRequest = invoice, maxFeeSats = 5, transferId = transferId) }
        }
        return Run(outcome, ssp.askedTransferIds, state.methods)
    }

    @Test(timeout = 60_000)
    fun resumingAsksTheSspAgainUntilItAnswersWithoutSwappingAgain() = runBlocking {
        val held = StubSsp.Reply.Held(LightningResumeTests.regtestInvoice())
        val run = resume(listOf(StubSsp.Reply.GraphQLError("Something went wrong.", null), held))
        assertEquals("request", run.outcome.getOrNull())
        assertEquals(listOf(transferId, transferId), run.asked)
        assertEquals(listOf("query_htlc"), run.methods)
    }

    @Test(timeout = 60_000)
    fun aResumedSendTheSspRefusesIsLeftUnknownItMayHoldTheRequestFromBefore() = runBlocking {
        val run = resume(listOf(StubSsp.Reply.GraphQLError("refused", "InvalidInputException")))
        assertEquals(transferId, run.outcome.incompleteSend().transferId)
        assertEquals(1, run.asked.size)
    }

    @Test(timeout = 60_000)
    fun aResumeWhoseLookupFailsReportsTheSendIncompleteUnderItsIdAskingTheSspNothing() = runBlocking {
        val run = resume(listOf(StubSsp.Reply.Held(LightningResumeTests.regtestInvoice())), lookupFails = true)
        assertEquals(transferId, run.outcome.incompleteSend().transferId)
        assertEquals(emptyList<String>(), run.asked)
        assertEquals(listOf("query_htlc"), run.methods)
    }
}
