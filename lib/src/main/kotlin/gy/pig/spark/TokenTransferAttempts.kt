package gy.pig.spark

import com.google.protobuf.ByteString
import kotlinx.coroutines.CompletableDeferred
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
internal class TokenTransferAttempts {
    /** What a transfer asked for: a retry with the key must ask for the same. */
    data class Request(val tokenIdentifier: ByteString, val amount: BigInteger, val receiverIdentityPublicKey: ByteString)

    class Attempt(
        val request: Request,
        /** The transaction, as first built. */
        val transaction: TokenTransactionDraft,
        /** The outputs it spends. */
        val spentOutputs: List<OutputWithPreviousTransactionData>,
    )

    private class PendingAttempt(val request: Request, val deferred: CompletableDeferred<Attempt> = CompletableDeferred())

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
     * same [request], or runs [build] once and remembers it. A key reused for a different [request]
     * is refused with [SparkError.InvalidArgument].
     */
    suspend fun resolve(key: String, request: Request, build: suspend () -> Attempt): Attempt {
        var leader: PendingAttempt? = null
        val waiter: CompletableDeferred<Attempt>? = synchronized(lock) {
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
            PendingAttempt(request).also {
                inFlight[key] = it
                leader = it
            }
            null
        }
        if (waiter != null) return waiter.await()
        val pending = checkNotNull(leader)
        return try {
            val built = build()
            synchronized(lock) {
                inFlight.remove(key)
                storeLocked(built, key)
            }
            pending.deferred.complete(built)
            built
        } catch (e: Throwable) {
            synchronized(lock) { inFlight.remove(key) }
            pending.deferred.completeExceptionally(e)
            throw e
        }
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
