package gy.pig.spark

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import spark.Spark
import uniffi.spark_frost.getTaprootPubkey

/**
 * The fee of the direct ("watchtower") transaction chain, pinned to the reference SDK's vectors
 * (`transaction-fee.test.ts`, and the "createRefundTxsForLightning fee cap" cases of
 * `htlc-transactions.test.ts`). The fee is the flat 955 sats, nothing when the amount cannot
 * cover it, and 694 for exactly 1024 sats. The flat fee would leave that one amount a 69-sat
 * direct output, which no node relays; the capped fee puts it on the 330-sat dust limit. Ported
 * from the Swift SDK's `DirectFeeTests.swift`; all but the first test build transactions with the
 * FROST library (see [NativeFrost]).
 */
class DirectFeeTests {
    private val config = SparkConfig(network = SparkNetwork.MAINNET)
    private val signer = SparkSigner.fromMnemonic(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        account = 0,
    )
    private val receiver = signer.identityPublicKey
    private val sender = signer.deriveLeafSigningKeyPair("sender").second
    private val verifyingKey = signer.deriveLeafSigningKeyPair("leaf").second

    /** A leaf's node outputs and the payouts expected of its three refunds. */
    private class RefundCase(val value: ULong, val directValue: ULong, val cpfpRefund: ULong, val directFromCpfpRefund: ULong, val directRefund: ULong,)

    private fun p2tr(key: ByteArray): ByteArray = byteArrayOf(0x51, 0x20) + getTaprootPubkey(key).copyOfRange(1, 33)

    private fun tx(timelock: UInt, values: List<ULong>, tag: Int = 0x11): ByteArray = RawTransaction(
        version = 3u,
        inputs = listOf(RawTransaction.Input(previousTxid = bytes(tag, 32), previousIndex = 0u, sequence = (1u shl 30) or timelock)),
        outputs = values.map { RawTransaction.Output(value = it, scriptPubKey = p2tr(verifyingKey)) },
        locktime = 0u,
        hasWitnessSerialization = false,
    ).serialized(includeWitness = true)

    private fun payout(rawTx: ByteArray): ULong = RawTransaction.parse(rawTx).outputs[0].value

    /**
     * A leaf whose CPFP node transaction holds [value] and whose direct node transaction holds
     * [directValue], with a refund at timelock 2000.
     */
    private fun leaf(value: ULong, directValue: ULong): Spark.TreeNode = Spark.TreeNode.newBuilder()
        .setId("leaf")
        .setVerifyingPublicKey(verifyingKey.toByteString())
        .setNodeTx(tx(timelock = 1000u, values = listOf(value)).toByteString())
        .setDirectTx(tx(timelock = 1050u, values = listOf(directValue), tag = 0x33).toByteString())
        .setRefundTx(tx(timelock = 2000u, values = listOf(value), tag = 0x22).toByteString())
        .build()

    @Test
    fun theFeeIsTheFlat955SatsNothingBelowItAnd694ForExactly1024Sats() {
        assertEquals(694uL, directFee(1024uL))
        assertEquals(SPARK_DUST_LIMIT_SATS, 1024uL - directFee(1024uL))
        val payouts = listOf(
            1024uL to 330uL, 1023uL to 68uL, 1025uL to 70uL, 955uL to 955uL, 956uL to 1uL,
            330uL to 330uL, 0uL to 0uL, 2048uL to 1093uL, 100_000uL to 99_045uL,
        )
        for ((amount, expected) in payouts) {
            assertEquals("amount $amount", expected, amount - directFee(amount))
        }
        for (amount in 0uL..4096uL) {
            assertEquals("amount $amount", expectedPayout(amount), amount - directFee(amount))
        }
    }

    @Test
    fun aNodePairsDirectTransactionPaysTheParentOutputLessItsFeeTheCpfpOnePaysItWhole() {
        NativeFrost.assume()
        val address = leafNodeAddress(verifyingKey, SparkNetwork.MAINNET)
        for (amount in listOf(900uL, 955uL, 956uL, 1023uL, 1024uL, 1025uL, 1979uL, 100_000uL)) {
            // Our output sits at vout 1, behind a sibling, as after a split.
            val parent = tx(timelock = 0u, values = listOf(3_000uL, amount))
            val pair = nodeTxPair(parentTx = parent, vout = 1u, address = address, sequence = 1900u, directSequence = 1950u)
            assertEquals("amount $amount", amount, payout(pair.cpfp.tx))
            assertEquals("amount $amount", expectedPayout(amount), payout(pair.direct.tx))
        }
    }

    @Test
    fun eachDirectRefundIsChargedTheFeeForTheOutputItSpends() {
        NativeFrost.assume()
        val cases = listOf(
            RefundCase(value = 1024uL, directValue = 330uL, cpfpRefund = 1024uL, directFromCpfpRefund = 330uL, directRefund = 330uL),
            // The direct node output is 1024, so the direct refund needs the capped fee while the
            // direct-from-CPFP refund pays the flat one: two different fees in one trio.
            RefundCase(value = 1979uL, directValue = 1024uL, cpfpRefund = 1979uL, directFromCpfpRefund = 1024uL, directRefund = 330uL),
            RefundCase(value = 100_000uL, directValue = 99_045uL, cpfpRefund = 100_000uL, directFromCpfpRefund = 99_045uL, directRefund = 98_090uL),
            // A leaf made before the cap keeps its 69-sat direct node output; only the
            // direct-from-CPFP refund improves.
            RefundCase(value = 1024uL, directValue = 69uL, cpfpRefund = 1024uL, directFromCpfpRefund = 330uL, directRefund = 69uL),
        )
        for (expected in cases) {
            val node = leaf(value = expected.value, directValue = expected.directValue)
            val (cpfp, direct) = computeNextSequences(node.refundTx.toByteArray())
            val trio = leafRefundTrio(node = node, receivingPubkey = receiver, network = "mainnet", sequence = cpfp, directSequence = direct)
            val label = "leaf ${expected.value}, direct node ${expected.directValue}"
            assertEquals(label, expected.cpfpRefund, payout(trio.cpfpRefund.tx))
            assertEquals(label, expected.directFromCpfpRefund, payout(trio.directFromCpfpRefund.tx))
            val directTx = trio.directRefund ?: throw AssertionError("no direct refund: $label")
            assertEquals(label, expected.directRefund, payout(directTx.tx))
            // The second binding call must not change the other refunds' sequences.
            assertEquals(label, direct, RawTransaction.parse(directTx.tx).inputs[0].sequence)
            assertArrayEquals(label, RawTransaction.parse(node.directTx.toByteArray()).txid, RawTransaction.parse(directTx.tx).inputs[0].previousTxid)
        }
    }

    @Test
    fun aRenewed1024SatLeafKeepsItsDirectTransactionsOnTheDustLimit() {
        NativeFrost.assume()
        val parent = Spark.TreeNode.newBuilder()
            .setId("parent")
            .setNodeTx(tx(timelock = 0u, values = listOf(3_000uL, 1024uL)).toByteString())
            .build()
        val node = leaf(value = 1024uL, directValue = 69uL).toBuilder()
            .setParentNodeId(parent.id)
            .setVout(1)
            .setNodeTx(tx(timelock = 150u, values = listOf(1024uL)).toByteString())
            .build()

        val renewed = nodeRenewalTransactions(node = node, parent = parent, signingPublicKey = sender, config = config)
        val split = renewed.split!!
        assertEquals(1024uL, payout(split.cpfp.tx))
        assertEquals(330uL, payout(split.direct.tx))
        assertEquals(1024uL, payout(renewed.node.cpfp.tx))
        assertEquals(330uL, payout(renewed.node.direct.tx))
        assertEquals(1024uL, payout(renewed.refunds.cpfpRefund.tx))
        assertEquals(330uL, payout(renewed.refunds.directFromCpfpRefund.tx))
        assertEquals(330uL, payout(renewed.refunds.directRefund!!.tx))

        val refundRenewed = refundRenewalTransactions(node = node, parent = parent, signingPublicKey = sender, config = config)
        assertEquals(330uL, payout(refundRenewed.node.direct.tx))
        assertEquals(330uL, payout(refundRenewed.refunds.directFromCpfpRefund.tx))
    }

    @Test
    fun aLightningSendsHtlcRefundsKeepA1024SatLeafOnTheDustLimit() {
        NativeFrost.assume()
        // The reference SDK's two cases.
        val cases = listOf(
            RefundCase(value = 1024uL, directValue = 330uL, cpfpRefund = 1024uL, directFromCpfpRefund = 330uL, directRefund = 330uL),
            RefundCase(value = 100_000uL, directValue = 99_045uL, cpfpRefund = 100_000uL, directFromCpfpRefund = 99_045uL, directRefund = 98_090uL),
        )
        for (expected in cases) {
            val refunds = lightningHtlcRefunds(
                node = leaf(value = expected.value, directValue = expected.directValue),
                paymentHash = bytes(0x5A, 32),
                receiverPubKey = receiver,
                senderIdentityPubKey = sender,
                network = "mainnet",
            )
            val label = "leaf ${expected.value}"
            assertEquals(label, expected.cpfpRefund, payout(refunds.cpfpRefund.tx))
            assertEquals(label, expected.directFromCpfpRefund, payout(refunds.directFromCpfpRefund.tx))
            assertEquals(label, expected.directRefund, payout(refunds.directRefund!!.tx))
        }
    }

    private companion object {
        /**
         * What the direct chain pays out of a parent output, written out with literals rather than
         * derived from [directFee], as in the reference SDK's test.
         */
        fun expectedPayout(amount: ULong): ULong = when {
            amount == 1024uL -> 330uL
            amount > 955uL -> amount - 955uL
            else -> amount
        }
    }
}
