package gy.pig.spark

import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The official SDK's auth middleware drops a token the operator rejects, authenticates again and
 * re-issues the call; the reference SDK also shares one authentication among concurrent callers
 * and retries whole challenge exchanges. These tests run the wallet's real transport stack
 * against a local operator stand-in. Ported from the Swift SDK's `AuthRetryTests.swift`.
 */
class AuthRetryTests {

    private fun unauthenticatedCode(error: Throwable): Status.Code? = error.grpcStatus?.code

    @Test(timeout = 60_000)
    fun aTokenTheOperatorRejectsBeforeRespondingIsDroppedAndTheCallReissuedWithAFreshOne() = runBlocking {
        val state = FakeOperatorState(rejection = FakeOperatorState.Rejection.BEFORE_HEADERS) { it == "session-1" }
        val leaves = withFakeOperator(state) { it.getLeaves() }
        assertTrue(leaves.isEmpty())
        assertEquals(listOf("session-1", "session-2"), state.issuedTokens)
        assertEquals(listOf("query_nodes Bearer session-1", "query_nodes Bearer session-2"), state.calls)
    }

    /**
     * Unlike grpc-swift, which fails a call rejected after its response headers, the Kotlin
     * interceptor holds headers back until the first message, so such a call is re-issued too:
     * the operators only answer UNAUTHENTICATED before any handler ran.
     */
    @Test(timeout = 60_000)
    fun aRejectionSentAfterTheResponseHeadersIsReissuedWithAFreshToken() = runBlocking {
        val state = FakeOperatorState(rejection = FakeOperatorState.Rejection.AFTER_HEADERS) { it == "session-1" }
        withFakeOperator(state) { wallet ->
            wallet.getLeaves()
            // The fresh token stays cached: the next call authenticates no more.
            wallet.getLeaves()
        }
        assertEquals(listOf("session-1", "session-2"), state.issuedTokens)
        assertEquals(
            listOf("query_nodes Bearer session-1", "query_nodes Bearer session-2", "query_nodes Bearer session-2"),
            state.calls,
        )
    }

    @Test(timeout = 60_000)
    fun aTokenThatIsNeverAcceptedFailsAfterTheRetryPolicysAttempts() = runBlocking {
        val state = FakeOperatorState(rejection = FakeOperatorState.Rejection.BEFORE_HEADERS) { true }
        withFakeOperator(state) { wallet ->
            val error = runCatching { wallet.getLeaves() }.exceptionOrNull()
            assertEquals(Status.Code.UNAUTHENTICATED, error?.let(::unauthenticatedCode))
        }
        assertEquals(listOf("session-1", "session-2", "session-3"), state.issuedTokens)
        assertEquals(AuthRetryInterceptor.MAX_ATTEMPTS, state.calls.size)
    }

    @Test(timeout = 60_000)
    fun concurrentCallsShareOneAuthentication() = runBlocking {
        val state = FakeOperatorState { false }
        state.verifyDelayMillis = 300
        withFakeOperator(state) { wallet ->
            coroutineScope {
                (0 until 5).map { async { wallet.getLeaves() } }.awaitAll()
            }
        }
        assertEquals(1, state.challengesIssued)
        assertEquals(listOf("session-1"), state.issuedTokens)
        assertEquals(5, state.calls.size)
    }

    /** Runs [body] with the authenticator alone, on the operator stand-in serving [state], with [budget]. */
    private suspend fun <T> withAuthenticator(
        state: FakeOperatorState,
        budget: Duration = SparkAuthenticator.DEFAULT_BUDGET,
        body: suspend (getToken: suspend () -> String) -> T,
    ): T {
        val server = FakeOperator.start(state)
        val address = "http://127.0.0.1:${server.port}"
        val manager = GrpcConnectionManager(listOf(address), allowsPlaintext = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val authenticator = SparkAuthenticator(ServerClock(), scope, budget)
        val signer = SparkSigner.fromMnemonic(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        )
        try {
            return body { authenticator.getToken(manager, address, signer) }
        } finally {
            scope.cancel()
            manager.close()
            server.shutdownNow()
        }
    }

    private fun elapsedSince(startNanos: Long): Duration = (System.nanoTime() - startNanos).nanoseconds

    @Test(timeout = 60_000)
    fun allOfAnAuthenticationsExchangesShareOneTimeBudgetTheReferenceSdks10Seconds() = runBlocking {
        assertEquals(10.seconds, SparkAuthenticator.DEFAULT_BUDGET)
        val state = FakeOperatorState { false }
        state.verifyDelayMillis = 5_000
        val started = System.nanoTime()
        val error = withAuthenticator(state, budget = 500.milliseconds) { getToken -> runCatching { getToken() }.exceptionOrNull() }
        assertEquals(error.toString(), Status.Code.DEADLINE_EXCEEDED, error?.grpcStatus?.code)
        assertTrue(error.toString(), error?.grpcStatus?.description.orEmpty().contains("no session token within"))
        // The exchange the budget cut short is the cause.
        assertEquals(Status.Code.DEADLINE_EXCEEDED, error?.cause?.grpcStatus?.code)
        // One exchange spent the budget; none was started after it.
        assertTrue(elapsedSince(started).toString(), elapsedSince(started) < 3.seconds)
        assertEquals(1, state.challengesIssued)
        assertTrue(state.issuedTokens.isEmpty())
    }

    /** Kotlin had this before the budget: a caller waits through [kotlinx.coroutines.Deferred.await]. */
    @Test(timeout = 60_000)
    fun aCallerThatStopsWaitingLeavesTheSharedAuthenticationToTheOthers() = runBlocking {
        val state = FakeOperatorState { false }
        state.verifyDelayMillis = 1_000
        withAuthenticator(state) { getToken ->
            val started = System.nanoTime()
            val first = async { getToken() }
            delay(200)
            first.cancel()
            val outcome = runCatching { first.await() }.exceptionOrNull()
            assertTrue(outcome.toString(), outcome is CancellationException)
            assertTrue(elapsedSince(started).toString(), elapsedSince(started) < 800.milliseconds)
            // The authentication it started goes on, and the next caller gets its session.
            assertEquals("session-1", getToken())
        }
        assertEquals(1, state.challengesIssued)
        assertEquals(listOf("session-1"), state.issuedTokens)
    }

    @Test(timeout = 60_000)
    fun anExpiredOrAlreadyUsedChallengeIsReplacedByAFreshOneOtherRefusalsEndAuthentication() = runBlocking {
        val state = FakeOperatorState { false }
        state.failNextVerifications(
            listOf(
                Status.FAILED_PRECONDITION.withDescription("challenge validation failed: expired: challenge expired 3 seconds ago"),
                Status.FAILED_PRECONDITION.withDescription("challenge validation failed: challenge reused: nonce already used"),
            ),
        )
        withFakeOperator(state) { it.getLeaves() }
        assertEquals(3, state.challengesIssued)
        assertEquals(listOf("session-1"), state.issuedTokens)

        val refused = FakeOperatorState { false }
        refused.failNextVerifications(
            listOf(Status.FAILED_PRECONDITION.withDescription("signature verification failed under both ECDSA and Schnorr")),
        )
        withFakeOperator(refused) { wallet ->
            val error = runCatching { wallet.getLeaves() }.exceptionOrNull()
            assertEquals(Status.Code.FAILED_PRECONDITION, error?.grpcStatus?.code)
        }
        assertEquals(1, refused.challengesIssued)
        assertTrue(refused.issuedTokens.isEmpty())
    }

    @Test(timeout = 60_000)
    fun aConnectionFailureDuringTheExchangeIsRetriedAfterAPause() = runBlocking {
        val state = FakeOperatorState { false }
        state.failNextVerifications(listOf(Status.UNAVAILABLE.withDescription("connection reset")))
        withFakeOperator(state) { it.getLeaves() }
        assertEquals(2, state.challengesIssued)
        assertEquals(listOf("session-1"), state.issuedTokens)
    }

    @Test
    fun onlyTheRejectedTokenIsInvalidated() = runBlocking {
        val state = FakeOperatorState { false }
        withFakeOperator(state) { wallet ->
            val first = wallet.authenticator.getToken(wallet.connectionManager, wallet.config.coordinatorAddress, wallet.signer)
            // A late rejection of some older token leaves the current one cached.
            wallet.authenticator.invalidate(wallet.config.coordinatorAddress, wallet.signer, "session-0")
            assertEquals(first, wallet.authenticator.getToken(wallet.connectionManager, wallet.config.coordinatorAddress, wallet.signer))
            wallet.authenticator.invalidate(wallet.config.coordinatorAddress, wallet.signer, first)
            assertEquals("session-2", wallet.authenticator.getToken(wallet.connectionManager, wallet.config.coordinatorAddress, wallet.signer))
        }
        assertEquals(listOf("session-1", "session-2"), state.issuedTokens)
    }
}
