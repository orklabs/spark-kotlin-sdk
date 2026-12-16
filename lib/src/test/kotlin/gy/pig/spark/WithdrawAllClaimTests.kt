package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import spark.Spark
import uniffi.spark_frost.encryptEcies
import uniffi.spark_frost.getTaprootPubkey

/**
 * [withdrawAll] holds `spendLock` from its claim of what has arrived to the exit, and a claim is
 * followed by a renewal of the claimed leaves, which `spendLock` covers too. The lock is not
 * re-entrant: in 0.4.0 the renewal asked for it again, so a payment that arrived after the quote
 * left [withdrawAll] waiting for itself, with nothing sent and every later send waiting behind it.
 * Ported from the Swift SDK's `WithdrawAllClaimTests.swift`; needs the FROST library (see
 * [NativeFrost]).
 */
class WithdrawAllClaimTests {
    private val payoutAddress = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
    private val feeSats = 7L
    private val me = KeyDerivation.fromMnemonic(FAKE_WALLET_MNEMONIC, account = 0).identityPublicKey
    private val sender = KeyDerivation.fromMnemonic("legal winner thank year wave sausage worth useful legal winner thank yellow", account = 0)

    // ── A payment on its way to the wallet ──────────────────────────────────

    private fun tx(previousTxid: ByteArray, vout: UInt, timelock: UInt, outputs: List<Long>): ByteArray {
        val script = byteArrayOf(0x51, 0x20) + getTaprootPubkey(me).copyOfRange(1, 33)
        return RawTransaction(
            version = 3u,
            inputs = listOf(RawTransaction.Input(previousTxid = previousTxid, previousIndex = vout, sequence = (1u shl 30) or timelock)),
            outputs = outputs.map { RawTransaction.Output(value = it.toULong(), scriptPubKey = script) },
            locktime = 0u,
            hasWitnessSerialization = false,
        ).serialized(includeWitness = true)
    }

    /** The node the leaves of [values] hang from, one output each. */
    private fun parentNode(values: List<Long>): Spark.TreeNode = Spark.TreeNode.newBuilder()
        .setId("parent")
        .setStatus("SPLITTED")
        .setNodeTx(tx(bytes(0xCD, 32), vout = 0u, timelock = 0u, outputs = values).toByteString())
        .build()

    /**
     * A payment of one leaf, output [vout] of [parent], as the operators list it before it is
     * claimed. Its refund timelock is down to 100, so it must be renewed before it can move on.
     */
    private fun payment(id: String, leafId: String, vout: Int, parent: Spark.TreeNode): Spark.Transfer {
        val parentTx = RawTransaction.parse(parent.nodeTx.toByteArray())
        val value = parentTx.outputs[vout].value.toLong()
        val nodeTx = tx(parentTx.txid, vout = vout.toUInt(), timelock = 2000u, outputs = listOf(value))
        val refundTx = tx(RawTransaction.parse(nodeTx).txid, vout = 0u, timelock = 100u, outputs = listOf(value)).toByteString()
        val node = Spark.TreeNode.newBuilder()
            .setId(leafId)
            .setTreeId("tree")
            .setValue(value)
            .setParentNodeId(parent.id)
            .setVout(vout)
            .setVerifyingPublicKey(me.toByteString())
            .setNodeTx(nodeTx.toByteString())
            .setRefundTx(refundTx)
            .build()

        val secretCipher = encryptEcies(bytes(0x42, 32), me)
        val digest = TransferLeafVerifier.payloadHash(leafId, id, secretCipher)
        val payment = storedTransfer(
            id = id,
            sender = sender.identityPublicKey,
            leaves = listOf(leafId to me),
            status = Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED,
        )
        val leaf = payment.getLeaves(0).toBuilder()
            .setLeaf(node)
            .setSecretCipher(secretCipher.toByteString())
            .setSignature(sender.signCompactECDSA(digest, sender.identityPrivateKey).toByteString())
            .setIntermediateRefundTx(refundTx)
        return payment.toBuilder().setLeaves(0, leaf).build()
    }

    // ── What the SSP answers ────────────────────────────────────────────────

    private val feeQuote = StubSsp.Reply.Json(
        """
        {"data": {"coop_exit_fee_estimates": {"speed_fast": {
            "user_fee": {"original_value": 3, "original_unit": "SATOSHI"},
            "l1_broadcast_fee": {"original_value": 4, "original_unit": "SATOSHI"}
        }}}}
        """,
    )

    /** An exit of [leafCount] leaves that pays [payoutSats] to the payout address. */
    private fun exit(payoutSats: Long, leafCount: Int): StubSsp.Reply {
        val sspScript = byteArrayOf(0x00, 0x14) + bytes(0x99, 20)
        val exit = RawTransaction(
            version = 2u,
            inputs = listOf(RawTransaction.Input(previousTxid = bytes(0xAB, 32), previousIndex = 0u)),
            outputs = listOf(
                RawTransaction.Output(value = 50_000uL, scriptPubKey = sspScript),
                RawTransaction.Output(
                    value = payoutSats.toULong(),
                    scriptPubKey = BitcoinAddress.scriptPubKey(payoutAddress, SparkNetwork.REGTEST),
                ),
            ),
            locktime = 0u,
            hasWitnessSerialization = true,
        )
        val connector = RawTransaction(
            version = 2u,
            inputs = listOf(RawTransaction.Input(previousTxid = exit.txid, previousIndex = 0u)),
            outputs = List(leafCount + 1) { RawTransaction.Output(value = 330uL, scriptPubKey = sspScript) },
            locktime = 0u,
            hasWitnessSerialization = false,
        )
        return StubSsp.Reply.Json(
            """
            {"data": {"request_coop_exit": {"request": {
                "raw_coop_exit_transaction": "${exit.serialized(includeWitness = true).toHexString()}",
                "raw_connector_transaction": "${connector.serialized(includeWitness = true).toHexString()}",
                "coop_exit_txid": "${exit.txidHex}"
            }}}}
            """,
        )
    }

    private val exitCompleted = StubSsp.Reply.Json("""{"data": {"complete_coop_exit": {"request": {"id": "exit"}}}}""")

    // ── Against an operator ─────────────────────────────────────────────────

    @Test(timeout = 60_000)
    fun aPaymentThatArrivesAfterTheQuoteIsClaimedRenewedAndLeavesWithTheRest(): Unit = runBlocking {
        NativeFrost.assume()
        val parent = parentNode(listOf(5_000, 3_000))
        val coordinator = FakeOperatorState { false }
        coordinator.setNodes(listOf(parent))
        coordinator.setPendingTransfers(listOf(payment("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b", leafId = "quoted", vout = 0, parent = parent)))
        val late = payment("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5c", leafId = "late", vout = 1, parent = parent)

        val payoutSats = 8_000 - feeSats
        val ssp = StubSsp(listOf(feeQuote, feeQuote, exit(payoutSats, leafCount = 2), exitCompleted))
        withFakeOperators(listOf(coordinator, FakeOperatorState { false }), ssp) { wallet ->
            val quote = wallet.quoteWithdrawAll(payoutAddress)
            assertEquals(5_000L, quote.spendableSats)
            assertEquals(1, quote.leafCount)

            coordinator.setPendingTransfers(listOf(late))
            val result = wallet.withdrawAll(payoutAddress)
            assertEquals(8_000L, result.sentSats)
            assertEquals(payoutSats, result.payoutSats)
            assertEquals(0L, result.unrenewedSats)
            assertEquals(0L, result.unclaimedSats)

            // Nothing is left, and the locks are free for the next call.
            assertEquals(emptyList<SparkLeaf>(), wallet.getSpendableLeaves())
            assertEquals(0, wallet.claimAllPendingTransfers())
        }

        assertEquals(listOf("quoted", "late"), coordinator.renewals.map { it.request.leafId })
        val exits = coordinator.cooperativeExits
        assertEquals(1, exits.size)
        assertEquals(listOf("late", "quoted"), exits.single().transfer.transferPackage.leavesToSendList.map { it.leafId }.sorted())
    }
}
