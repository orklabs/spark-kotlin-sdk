package gy.pig.spark

/**
 * Typed errors for the failures the SDK recognises: input it refuses, answers it does not trust,
 * and protocol failures it can name.
 *
 * Not every failure is a `SparkError`, and the list below is not exhaustive. Notably, a gRPC call
 * that still fails once the retry policy is exhausted (a deadline after 60 s, an operator that
 * cannot be reached) throws `io.grpc.StatusException`; an SSP request that cannot connect or times
 * out throws `java.io.IOException`; and an SSP answer that is not the JSON expected can throw
 * `org.json.JSONException`. A Lightning send already under way wraps them in
 * [LightningSendIncomplete] or, when the SSP refused it, [LightningSendRefused]. A cancelled call
 * throws `CancellationException`.
 *
 * `SparkError` is a `sealed class`, so an exhaustive `when` over its subtypes is
 * checked by the compiler. Use the structured payload (e.g. [InsufficientBalance.need]
 * / [InsufficientBalance.have]) to drive user-facing messages instead of parsing the
 * `message` string.
 *
 * ```kotlin
 * try {
 *     wallet.send(receiverSparkAddress = "spark1...", amountSats = 500)
 * } catch (e: SparkError) {
 *     when (e) {
 *         is SparkError.InsufficientBalance -> ui.showLowBalance(e.need, e.have)
 *         is SparkError.AuthenticationFailed -> auth.reLogin()
 *         is SparkError.FeeExceedsLimit -> ui.showFeeTooHigh(e.feeSats, e.maxFeeSats)
 *         is SparkError.UntrustedResponse -> ui.showServiceProblem() // nothing was signed
 *         is SparkError.LightningSendIncomplete -> retryLater(e.transferId)
 *         is SparkError.GraphqlError,
 *         is SparkError.FrostSigningFailed -> ui.showTransientFailure()
 *         else -> log.warn("Unexpected SDK error", e)
 *     }
 * } catch (e: io.grpc.StatusException) {
 *     ui.showTransientFailure() // an operator failed or timed out
 * } catch (e: java.io.IOException) {
 *     ui.showTransientFailure() // the SSP could not be reached or timed out
 * } catch (e: org.json.JSONException) {
 *     ui.showServiceProblem() // the SSP answered something other than the JSON expected
 * }
 * ```
 */
public sealed class SparkError(override val message: String) : Exception(message) {
    /** BIP-39 / BIP-32 derivation failed (invalid mnemonic, invalid path, etc.). */
    public data object KeyDerivationFailed : SparkError("Key derivation failed")

    /** The wallet doesn't have enough spendable sats to cover the requested transfer. */
    public data class InsufficientBalance(val need: Long, val have: Long) : SparkError("Insufficient balance: need $need sats, have $have sats")

    /** SSP or Spark operator rejected the auth handshake. */
    public data class AuthenticationFailed(val msg: String) : SparkError("Authentication failed: $msg")

    /**
     * An operator address in the wallet's configuration is not a valid URL. A gRPC call that fails
     * throws `io.grpc.StatusException`, not this.
     */
    public data class GrpcError(val msg: String) : SparkError("gRPC error: $msg")

    /** A GraphQL call to the SSP failed (HTTP, GraphQL `errors[]`, schema). */
    public data class GraphqlError(val msg: String) : SparkError("GraphQL error: $msg")

    /** A response from the operator or SSP was structurally invalid or missing a field. */
    public data class InvalidResponse(val msg: String) : SparkError("Invalid response: $msg")

    /** A FROST signing round failed (operator misbehaviour, key tweak mismatch). */
    public data class FrostSigningFailed(val msg: String) : SparkError("FROST signing failed: $msg")

    /**
     * A leaf's timelock is at the decrement floor — the coordinator refuses to move it
     * (send, swap, withdraw) until `renew_leaf` resets its refund timelock. See
     * `renewExhaustedLeaves`.
     */
    public data class LeafTimelockExhausted(val msg: String) : SparkError(msg)

    /** The requested capability isn't implemented in this SDK version yet. */
    public data class NotImplemented(val msg: String) : SparkError("Not implemented: $msg")

    /** A token transaction failed validation (bad metadata, invalid amount, etc.). */
    public data class TokenValidationFailed(val msg: String) : SparkError("Token validation failed: $msg")

    /** The wallet doesn't have enough of the given token to cover the transfer. */
    public data class InsufficientTokenBalance(val token: String, val need: String, val have: String) :
        SparkError("Insufficient token balance for $token: need $need, have $have")

    /** A caller-supplied argument is invalid (non-positive amount, bad key, ...). */
    public data class InvalidArgument(val msg: String) : SparkError("Invalid argument: $msg")

    /** Transaction bytes from an operator, the SSP, or a block explorer could not be parsed. */
    public data class MalformedTransaction(val msg: String) : SparkError("Malformed transaction: $msg")

    /**
     * A Bitcoin or Spark address is malformed, belongs to another network, or is a silent payment
     * address, which the SDK cannot pay.
     */
    public data class InvalidAddress(val msg: String) : SparkError("Invalid address: $msg")

    /** A BOLT-11 invoice is malformed or belongs to another network. */
    public data class InvalidInvoice(val msg: String) : SparkError("Invalid invoice: $msg")

    /** A BIP-39 mnemonic failed wordlist or checksum validation. */
    public data class InvalidMnemonic(val msg: String) : SparkError("Invalid mnemonic: $msg")

    /** A response from the SSP or a coordinator failed client-side validation. Nothing was signed. */
    public data class UntrustedResponse(val msg: String) : SparkError("Response failed validation: $msg")

    /** A quoted fee exceeds the limit the caller allowed. */
    public data class FeeExceedsLimit(val feeSats: Long, val maxFeeSats: Long) :
        SparkError("Quoted fee of $feeSats sats exceeds the allowed maximum of $maxFeeSats sats")

    /**
     * The coordinator may hold leaves for a lightning payment: it locked them but the SSP request
     * failed, the SSP answered with a send of another invoice or reported this one unpaid, or the
     * preimage swap failed in a way that leaves its outcome unknown. Retry `payLightningInvoice`
     * with the same invoice and [transferId] to resume, or reconcile via `getTransferFromSsp`.
     * Paying again under a new transfer id can pay twice.
     */
    public data class LightningSendIncomplete(val transferId: String, val reason: String) :
        SparkError("Lightning send incomplete for transfer $transferId: $reason")

    /**
     * The SSP refused to pay a lightning invoice after the coordinator took the send's swap. It saw
     * the transfer id for the first time in the one call it refused, so the invoice was almost
     * certainly not paid. The swap's leaves stay with the operators until it comes back, and
     * `SparkWallet.resolveSendOutcome` reports `SendOutcome.NotSent` then: pay again only after
     * that, under a new transfer id. [reason] is the SSP's name for the refusal and its message.
     */
    public data class LightningSendRefused(val transferId: String, val reason: String) :
        SparkError(
            "The SSP refused the Lightning payment of transfer $transferId ($reason). The invoice was almost " +
                "certainly not paid; its swap is held until the operators return it",
        )

    /**
     * A Spark send failed after its start call went out, and the operators cannot yet show whether
     * it committed: it may still complete. Resolve it with `SparkWallet.resolveSendOutcome` before
     * paying again, over Spark or any other rail, or send the same payment again under the same
     * [transferId], which the operators commit at most once. [reason] is the send's own error,
     * kept out of the message.
     */
    public data class SendOutcomeUnknown(val transferId: String, val reason: String) :
        SparkError(
            "Send outcome unknown for transfer $transferId. Resolve it with SparkWallet.resolveSendOutcome " +
                "before paying again, over Spark or any other rail, since it may still complete",
        )

    /**
     * A committed send already holds the transfer id: [transfer], from an earlier send under the
     * id or another request reusing it. Check that transfer before paying again, over Spark or any
     * other rail.
     */
    public data class TransferIdInUse(val transferId: String, val transfer: SparkTransfer) :
        SparkError(
            "Transfer id $transferId is already used by a committed send. Check that transfer before " +
                "paying again, over Spark or any other rail",
        )
}
