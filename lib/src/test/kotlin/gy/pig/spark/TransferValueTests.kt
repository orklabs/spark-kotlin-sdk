package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark

/**
 * What a transfer was worth to this wallet: the leaves it attributes to the wallet's own
 * participant edges, as the reference SDK computes `valueReceivedByWallet` and `valueSentByWallet`
 * (vectors from its `wallet-transfer-mapping.test.ts`). `totalValue` is the whole transfer across
 * every receiver, so a multi-receiver transfer paying this wallet 1 sat and someone else 9,999
 * used to read "received 10,000". Ported from the Swift SDK's `TransferValueTests.swift`.
 */
class TransferValueTests {
    private fun key(byte: Int): ByteArray = byteArrayOf(0x02) + bytes(byte, 32)

    private val alice = key(0xAA)
    private val bob = key(0xBB)
    private val ssp = key(0xCC)
    private val stranger = key(0xEE)

    private class Leaf(val value: Long, val sender: String = "", val receiver: String = "")

    private fun transfer(
        senders: List<Pair<String, ByteArray>> = emptyList(),
        receivers: List<Pair<String, ByteArray>> = emptyList(),
        leaves: List<Leaf>,
        totalValue: Long = 0,
    ): Spark.Transfer = Spark.Transfer.newBuilder()
        .setId("transfer")
        .setTotalValue(totalValue)
        .addAllSenders(senders.map { (id, key) -> Spark.TransferSender.newBuilder().setId(id).setIdentityPublicKey(key.toByteString()).build() })
        .addAllReceivers(
            receivers.map { (id, key) -> Spark.TransferReceiver.newBuilder().setId(id).setIdentityPublicKey(key.toByteString()).build() },
        )
        .addAllLeaves(
            leaves.mapIndexed { index, leaf ->
                Spark.TransferLeaf.newBuilder()
                    .setLeaf(Spark.TreeNode.newBuilder().setId("leaf-$index").setValue(leaf.value))
                    .setTransferSenderId(leaf.sender)
                    .setTransferReceiverId(leaf.receiver)
                    .build()
            },
        )
        .build()

    /** Alice sends 1,000 to the SSP, which pays Bob 500 and returns 400 to Alice as change. */
    private fun roundTrip(): Spark.Transfer = transfer(
        senders = listOf("sid-alice" to alice, "sid-ssp" to ssp),
        receivers = listOf("rid-ssp" to ssp, "rid-bob" to bob, "rid-alice" to alice),
        leaves = listOf(
            Leaf(1_000, sender = "sid-alice", receiver = "rid-ssp"),
            Leaf(500, sender = "sid-ssp", receiver = "rid-bob"),
            Leaf(400, sender = "sid-ssp", receiver = "rid-alice"),
        ),
        totalValue = 1_000,
    )

    /** `[received, sent]` for [wallet]. */
    private fun values(transfer: Spark.Transfer, wallet: ByteArray): List<Long> {
        val mapped = transfer.toSparkTransfer(wallet)
        return listOf(mapped.valueReceivedSats, mapped.valueSentSats)
    }

    @Test
    fun eachParticipantSeesWhatItReceivedAndSentNeverTheWholeTransfer() {
        assertEquals(listOf(400L, 1_000L), values(roundTrip(), alice))
        assertEquals(listOf(500L, 0L), values(roundTrip(), bob))
        assertEquals(listOf(1_000L, 900L), values(roundTrip(), ssp))
        assertEquals(listOf(0L, 0L), values(roundTrip(), stranger))
        assertEquals(1_000L, roundTrip().toSparkTransfer(alice).wholeTransferSats)
    }

    @Test
    fun anOrdinaryOneToOneSendAndASelfSend() {
        val send = transfer(
            senders = listOf("sid-alice" to alice),
            receivers = listOf("rid-bob" to bob),
            leaves = listOf(Leaf(1_000, sender = "sid-alice", receiver = "rid-bob")),
        )
        assertEquals(listOf(0L, 1_000L), values(send, alice))
        assertEquals(listOf(1_000L, 0L), values(send, bob))
        val selfSend = transfer(
            senders = listOf("sid-alice" to alice),
            receivers = listOf("rid-alice" to alice),
            leaves = listOf(Leaf(500, sender = "sid-alice", receiver = "rid-alice")),
        )
        assertEquals(listOf(500L, 500L), values(selfSend, alice))
    }

    @Test
    fun onlyLeavesNamingOneOfTheWalletsEdgesCountEverySuchEdgeDoes() {
        // A single receiver is partitioned by its edge id rather than summing every leaf.
        val mixed = transfer(receivers = listOf("rid-bob" to bob), leaves = listOf(Leaf(100, receiver = "rid-bob"), Leaf(800, receiver = "rid-other")))
        assertEquals(listOf(100L, 0L), values(mixed, bob))
        // An unattributed leaf next to a foreign-attributed one is not the wallet's.
        val partial = transfer(
            receivers = listOf("rid-alice" to alice),
            leaves = listOf(Leaf(100, receiver = "rid-alice"), Leaf(50), Leaf(900, receiver = "rid-other")),
        )
        assertEquals(listOf(100L, 0L), values(partial, alice))
        // A wallet holding two edges on one side gets both.
        val twoEdges = transfer(
            receivers = listOf("rid-a" to alice, "rid-b" to alice),
            leaves = listOf(Leaf(100, receiver = "rid-a"), Leaf(200, receiver = "rid-b")),
        )
        assertEquals(listOf(300L, 0L), values(twoEdges, alice))
    }

    @Test
    fun aTransferThatAttributesNothingToTheWalletReportsNothing() {
        // No participant edges at all.
        assertEquals(listOf(0L, 0L), values(transfer(leaves = listOf(Leaf(700), Leaf(300)), totalValue = 1_000), alice))
        // Edges, but leaves without attribution.
        val bare = transfer(senders = listOf("sid-alice" to alice), receivers = listOf("rid-bob" to bob), leaves = listOf(Leaf(1_000)))
        assertEquals(listOf(0L, 0L), values(bare, alice))
        assertEquals(listOf(0L, 0L), values(bare, bob))
        // An edge without an id would otherwise match every leaf whose edge id is unset.
        val emptyEdgeId = transfer(receivers = listOf("" to bob, "rid-ssp" to ssp), leaves = listOf(Leaf(900)))
        assertEquals(listOf(0L, 0L), values(emptyEdgeId, bob))
        // A receiver the transfer assigns no leaves to.
        val nothingForBob = transfer(
            senders = listOf("sid-alice" to alice),
            receivers = listOf("rid-ssp" to ssp, "rid-bob" to bob),
            leaves = listOf(Leaf(1_000, sender = "sid-alice", receiver = "rid-ssp")),
        )
        assertEquals(listOf(0L, 0L), values(nothingForBob, bob))
    }

    @Test
    fun theTransfersNetworkIsReportedAndNullForOneTheSdkDoesNotSupport() {
        fun on(network: Spark.Network): SparkNetwork? = roundTrip().toBuilder().setNetwork(network).build().toSparkTransfer(alice).network
        assertEquals(SparkNetwork.MAINNET, on(Spark.Network.MAINNET))
        assertEquals(SparkNetwork.REGTEST, on(Spark.Network.REGTEST))
        assertNull(on(Spark.Network.SIGNET))
        assertNull(on(Spark.Network.UNSPECIFIED))
    }

    @Test(timeout = 60_000)
    fun aPendingTransferOnAnotherNetworkIsRefusedNeverClaimed() = runBlocking {
        val state = FakeOperatorState { false }
        val claim = withFakeOperator(state) { wallet ->
            val me = wallet.signer.identityPublicKey
            val pending = transfer(
                senders = listOf("sid" to bob),
                receivers = listOf("rid" to me),
                leaves = listOf(Leaf(1_000, sender = "sid", receiver = "rid")),
            ).toBuilder()
                .setId("0199a8f0-0000-7000-8000-0000000000aa")
                .setStatus(Spark.TransferStatus.TRANSFER_STATUS_SENDER_KEY_TWEAKED)
                .setNetwork(Spark.Network.MAINNET)
                .setSenderIdentityPublicKey(bob.toByteString())
                .setReceiverIdentityPublicKey(me.toByteString())
                .build()
            state.setPendingTransfers(listOf(pending))
            wallet.claimPendingTransfers()
        }
        assertTrue(claim.claimedTransferIds.isEmpty())
        val failure = claim.failures.firstOrNull() ?: throw AssertionError("the transfer was not refused")
        assertEquals("0199a8f0-0000-7000-8000-0000000000aa", failure.transferId)
        val error = failure.error as? SparkError.UntrustedResponse ?: throw AssertionError("expected UntrustedResponse, got ${failure.error}")
        assertTrue(error.msg, error.msg.contains("network"))
        // Refused before any claim RPC.
        assertEquals(listOf("query_pending_transfers"), state.methods)
    }
}
