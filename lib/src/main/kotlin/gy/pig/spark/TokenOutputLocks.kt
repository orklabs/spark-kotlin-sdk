package gy.pig.spark

import spark_token.OutputWithPreviousTransactionData
import spark_token.TokenOutputStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Token outputs the wallet has picked for a transaction that may still be in flight, kept as the
 * reference SDK's `TokenOutputManager` keeps them. The operators report an output of a started
 * transaction as AVAILABLE until that transaction is signed, and of two transactions spending
 * one output they keep only one (the earlier client timestamp), so two sends from one wallet
 * must not pick the same outputs.
 *
 * A lock ends after [expiry] or once the operators report the output PENDING_OUTBOUND. The expiry
 * is 30 s, the default of the reference SDK's `TokenOutputManager`; its wallets configure 20 s.
 * The longer lock only keeps a failed send's outputs out of the next pick a little longer. A
 * failed send does not release its outputs early: the operators may already hold its transaction.
 *
 * @param monotonicNanos the monotonic clock, [System.nanoTime] outside tests.
 */
internal class TokenOutputLocks(val expiry: Duration = 30.seconds, private val monotonicNanos: () -> Long = System::nanoTime) {
    private data class LockEntry(val lockedAtNanos: Long, val ownerToken: Long)

    internal data class AcquiredOutputs(val outputs: List<OutputWithPreviousTransactionData>, val ownerToken: Long)

    /** When each locked output ([key]) was picked, on [monotonicNanos], plus its acquisition owner token. */
    private val lockedAt = HashMap<String, LockEntry>()
    private var nextOwnerToken = 0L

    /**
     * Picks with [select] among the [outputs] that can be spent (available and not locked) and
     * locks the picked ones. Picking and locking happen under one lock, so concurrent sends
     * never pick the same output; a pick that throws locks nothing.
     */
    @Synchronized
    fun acquire(
        outputs: List<OutputWithPreviousTransactionData>,
        select: (List<OutputWithPreviousTransactionData>) -> List<OutputWithPreviousTransactionData>,
    ): List<OutputWithPreviousTransactionData> = acquireWithOwner(outputs, select).outputs

    /**
     * Picks with [select] among spendable outputs, locks them under a unique owner token, and
     * returns both the selected outputs and the token needed for early release.
     */
    @Synchronized
    fun acquireWithOwner(
        outputs: List<OutputWithPreviousTransactionData>,
        select: (List<OutputWithPreviousTransactionData>) -> List<OutputWithPreviousTransactionData>,
    ): AcquiredOutputs {
        val now = monotonicNanos()
        lockedAt.values.removeAll { now - it.lockedAtNanos >= expiry.inWholeNanoseconds }
        // Pending on the operators: their status covers it from here.
        for (output in outputs) {
            if (output.output.hasStatus() && output.output.status == TokenOutputStatus.TOKEN_OUTPUT_STATUS_PENDING_OUTBOUND) {
                lockedAt.remove(key(output))
            }
        }
        val spendable = outputs.filter { isAvailable(it) && key(it) !in lockedAt }
        val selected = select(spendable)
        var token = ++nextOwnerToken
        if (token == 0L) token = ++nextOwnerToken
        for (output in selected) {
            lockedAt[key(output)] = LockEntry(now, token)
        }
        return AcquiredOutputs(selected, token)
    }

    /**
     * Releases locks for [outputs] owned by [ownerToken] when a send failed or was cancelled
     * *before* any RPC reached the coordinator. Entries whose lock expired and was re-acquired by
     * another send are left intact. Never call this once `broadcastTransaction` has been dispatched.
     */
    @Synchronized
    fun release(outputs: List<OutputWithPreviousTransactionData>, ownerToken: Long) {
        if (outputs.isEmpty() || ownerToken == 0L) return
        for (output in outputs) {
            val k = key(output)
            if (lockedAt[k]?.ownerToken == ownerToken) {
                lockedAt.remove(k)
            }
        }
    }

    companion object {
        /**
         * Whether the operators report [output] spendable: AVAILABLE, the only status the
         * reference SDK spends. PENDING_OUTBOUND outputs belong to a signed transaction that has
         * not finalized, and an output with no status says nothing either way.
         */
        fun isAvailable(output: OutputWithPreviousTransactionData): Boolean =
            output.output.hasStatus() && output.output.status == TokenOutputStatus.TOKEN_OUTPUT_STATUS_AVAILABLE

        /** The token transaction output that [output] is: previous transaction hash and vout. */
        fun key(output: OutputWithPreviousTransactionData): String =
            "${output.previousTransactionHash.toByteArray().toHexString()}:${output.previousTransactionVout.toUInt()}"
    }
}
