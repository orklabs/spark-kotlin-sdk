package gy.pig.spark

import uniffi.spark_frost.NodeTxPairResult
import uniffi.spark_frost.RefundTxTrioResult
import uniffi.spark_frost.constructNodeTxPair
import uniffi.spark_frost.constructRefundTxTrio

/**
 * Bitcoin Core's dust threshold for the P2TR outputs the direct transaction chain pays to:
 * 3000 sat/kvB over a 110 vB spend. `IsDust` is a strict `<`, so an output of exactly 330 relays.
 */
internal const val SPARK_DUST_LIMIT_SATS: ULong = 330uL

/** The one parent amount the flat fee would leave below the dust limit (1024 − 955 = 69). */
private const val FEE_CAPPED_AMOUNT_SATS: ULong = 1024uL

/**
 * The fee the direct ("watchtower") transaction chain deducts from a parent output of [amount]:
 * the reference SDK's `feeForAmount` (TS 0.12.0), which the operators accept. It is the flat
 * 955-sat fee, except:
 * - nothing when the amount cannot cover it, so the output keeps the whole amount;
 * - 694 for exactly 1024 sats, so the output lands on the 330-sat dust limit. The flat fee would
 *   pay out 69 sats, which no node relays, and the leaf would lose its on-chain defence against a
 *   holder of an older signed state.
 *
 * Consolidation splits balances into power-of-two leaves, so 1024-sat leaves are routine.
 * Port of the Swift SDK's `SparkWallet.directFee(forAmount:)`.
 */
internal fun directFee(amount: ULong): ULong {
    if (amount == FEE_CAPPED_AMOUNT_SATS) return FEE_CAPPED_AMOUNT_SATS - SPARK_DUST_LIMIT_SATS
    val flatFee = SPARK_DEFAULT_FEE_SATS.toULong()
    return if (amount > flatFee) flatFee else 0uL
}

/** The value of output [vout] of [tx], which must parse. */
private fun outputValue(tx: ByteArray, vout: UInt, context: String): ULong = RawTransaction.parse(tx, context = context).output(vout).value

/**
 * `constructNodeTxPair`, charging the direct node transaction the fee for the parent output it
 * spends.
 */
internal fun nodeTxPair(parentTx: ByteArray, vout: UInt, address: String, sequence: UInt, directSequence: UInt): NodeTxPairResult = constructNodeTxPair(
    parentTx = parentTx,
    vout = vout,
    address = address,
    sequence = sequence,
    directSequence = directSequence,
    feeSats = directFee(outputValue(parentTx, vout, "parent tx")),
)

/**
 * `constructRefundTxTrio` spending output 0 of the node transactions at the given refund
 * sequences, with each direct refund charged the fee for the output it spends. The binding applies
 * one fee to the whole trio, and the direct node transaction's output already had a fee deducted,
 * so it can owe a different one: a 1979-sat leaf's direct refund spends 1024 sats. That refund
 * then comes from a second call, as in the reference SDK's `createRefundTxs`.
 */
internal fun refundTxTrio(
    cpfpNodeTx: ByteArray,
    directNodeTx: ByteArray?,
    receivingPubkey: ByteArray,
    network: String,
    sequence: UInt,
    directSequence: UInt,
): RefundTxTrioResult {
    val cpfpFee = directFee(outputValue(cpfpNodeTx, 0u, "node tx"))
    fun trio(feeSats: ULong): RefundTxTrioResult = constructRefundTxTrio(
        cpfpNodeTx = cpfpNodeTx,
        directNodeTx = directNodeTx,
        vout = 0u,
        receivingPubkey = receivingPubkey,
        network = network,
        sequence = sequence,
        directSequence = directSequence,
        feeSats = feeSats,
    )
    val refunds = trio(cpfpFee)
    if (directNodeTx == null) return refunds
    val directRefundFee = directFee(outputValue(directNodeTx, 0u, "direct node tx"))
    if (directRefundFee == cpfpFee) return refunds
    return RefundTxTrioResult(
        cpfpRefund = refunds.cpfpRefund,
        directRefund = trio(directRefundFee).directRefund,
        directFromCpfpRefund = refunds.directFromCpfpRefund,
    )
}
