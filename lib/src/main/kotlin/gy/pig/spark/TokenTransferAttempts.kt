package gy.pig.spark

import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import spark_token.OutputWithPreviousTransactionData
import java.math.BigInteger

/**
 * Token transfers sent with an idempotency key, so a retry with the key resends the same
 * transaction rather than building another.
 *
 * The operators recognise the same transaction again. They answer a repeated key from their
 * idempotency records (kept 24 hours). Without the record, V3's `broadcast_transaction` answers
 * with the transaction stored under the partial transaction's hash, and V2's `start_transaction`
 * answers from the stored transaction while it is started, where `commit_transaction` of a
 * finalized transfer reports it finalized. A rebuilt transaction would differ in its client
 * timestamp, and in its outputs while the first transaction's outputs are spent or locked
 * ([TokenOutputLocks]), so it could not match what the operators answer for the key. Resending
 * never makes a second transfer: an attempt whose transaction expired unsent fails again, and a
 * new key starts a new transfer.
 */
internal class TokenTransferAttempts(private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),) {
    /** What a transfer asked for: a retry with the key must ask for the same. */
    data class Request(val tokenIdentifier: ByteString, val amount: BigInteger, val receiverIdentityPublicKey: ByteString)

    class Attempt(
        val request: Request,
        /** The transaction, as first built. */
        val transaction: TokenTransactionDraft,
        /** The outputs it spends. */
        val spentOutputs: List<OutputWithPreviousTransactionData>,
        /** Acquisition token from [TokenOutputLocks] (0 when unowned). */
        val lockOwner: Long = 0L,
    )

    private class PendingAttempt(val request: Request, val deferred: Deferred<Attempt>)

    private val lock = Any()

    /** Attempts by key, oldest first. */
    private val attempts = LinkedHashMap<String, Attempt>()

    /** Concurrent builds in progress by key so two calls with the same key build once. */
    private val inFlight = HashMap<String, PendingAttempt>()

    fun attempt(key: String): Attempt? = synchronized(lock) { attempts[key] }

    /** Remembers [attempt] under [key]; beyond [CAPACITY] keys the oldest is forgotten first. */
    fun remember(attempt: Attempt, key: String) {
        synchronized(lock) { storeLocked(attempt, key) }
    }

    /**
     * Atomically returns the remembered [Attempt] for [key], waits for an in-flight build of the
     * same [request], or runs [build] once on [scope] and remembers it. Running [build] on [scope]
     * isolates callers: cancelling one caller stops only its own wait and never cancels other
     * callers sharing [key]. A key reused for a different [request] is refused with
     * [SparkError.InvalidArgument].
     */
    suspend fun resolve(key: String, request: Request, build: suspend () -> Attempt): Attempt {
        val deferred: Deferred<Attempt> = synchronized(lock) {
            attempts[key]?.let { earlier ->
                if (earlier.request != request) {
                    throw SparkError.InvalidArgument("idempotency key $key was used for a different token transfer")
                }
                return earlier
            }
            inFlight[key]?.let { pending ->
                if (pending.request != request) {
                    throw SparkError.InvalidArgument("idempotency key $key was used for a different token transfer")
                }
                return@synchronized pending.deferred
            }
            val started = scope.async {
                val result = runCatching { build() }
                withContext(NonCancellable) {
                    synchronized(lock) {
                        inFlight.remove(key)
                        result.getOrNull()?.let { storeLocked(it, key) }
                    }
                }
                result.getOrThrow()
            }
            inFlight[key] = PendingAttempt(request, started)
            started
        }
        return deferred.await()
    }

    private fun storeLocked(attempt: Attempt, key: String) {
        // A key already remembered keeps its place in the order.
        attempts[key] = attempt
        while (attempts.size > CAPACITY) {
            attempts.remove(attempts.keys.first())
        }
    }

    companion object {
        /** How many keys are remembered. */
        const val CAPACITY = 1_000
    }
}
