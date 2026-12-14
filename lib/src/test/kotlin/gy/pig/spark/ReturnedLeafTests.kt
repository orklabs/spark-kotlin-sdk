package gy.pig.spark

import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import spark.Spark
import spark.Spark.RenewLeafRequest.SigningJobsCase
import uniffi.spark_frost.getTaprootPubkey

/**
 * A leaf from an outbound Lightning send that was returned (status RETURNED, 16). The wallet owns
 * it, but the HTLC refund signed for that send stays valid, so the leaf cannot move until it is
 * renewed: above a refund timelock of 300 only by re-signing its refunds one interval lower (the
 * decrement arm of `renew_leaf`), at or below 300 through the ordinary renewals. The SDK queried
 * AVAILABLE leaves only, so these sats dropped out of the balance, [withdrawAll] and the recovery
 * snapshot, and nothing could free them. Ported from the Swift SDK's `ReturnedLeafTests.swift`;
 * every test but [aRenewalCountsOnlyWhenTheOperatorsAnswerTheArmItAskedForWithTheRenewedNode]
 * builds transactions with the FROST library (see [NativeFrost]).
 */
class ReturnedLeafTests {
    private val signer = SparkSigner.fromMnemonic(
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
        account = 0,
    )
    private val verifyingKey = signer.identityPublicKey
    private val otherKey = signer.deriveLeafSigningKeyPair("sibling").second
    private val network = SparkNetwork.MAINNET.networkString

    private fun p2tr(key: ByteArray): ByteArray = byteArrayOf(0x51, 0x20) + getTaprootPubkey(key).copyOfRange(1, 33)

    private fun leafKey(id: String): ByteArray = signer.deriveLeafSigningKeyPair(id).second

    private fun tx(previousTxid: ByteArray, sequence: UInt, outputs: List<RawTransaction.Output>): ByteArray = RawTransaction(
        version = 3u,
        inputs = listOf(RawTransaction.Input(previousTxid = previousTxid, previousIndex = 0u, sequence = sequence)),
        outputs = outputs,
        locktime = 0u,
        hasWitnessSerialization = false,
    ).serialized(includeWitness = true)

    private fun txid(rawTx: ByteArray): ByteArray = RawTransaction.parse(rawTx).txid

    private fun parse(rawTx: ByteString): RawTransaction = RawTransaction.parse(rawTx.toByteArray())

    /**
     * A 5,000-sat leaf owned by the wallet, with a node transaction at 2000, its direct node
     * transaction, and all three refunds; [refundTimelock] is the CPFP refund's.
     */
    private fun leafNode(id: String, status: String, refundTimelock: UInt): Spark.TreeNode {
        val parentTxid = bytes(0xAB, 32)
        val nodeTx = tx(parentTxid, (1u shl 30) or 2000u, listOf(RawTransaction.Output(5_000uL, p2tr(verifyingKey))))
        val directTx = tx(parentTxid, (1u shl 30) or 2050u, listOf(RawTransaction.Output(4_045uL, p2tr(verifyingKey))))
        val ownRefund = listOf(RawTransaction.Output(4_045uL, p2tr(leafKey(id))))
        return Spark.TreeNode.newBuilder()
            .setId(id)
            .setTreeId("tree")
            .setValue(5_000)
            .setStatus(status)
            .setOwnerIdentityPublicKey(signer.identityPublicKey.toByteString())
            .setVerifyingPublicKey(verifyingKey.toByteString())
            .setNodeTx(nodeTx.toByteString())
            .setDirectTx(directTx.toByteString())
            .setRefundTx(tx(txid(nodeTx), (1u shl 30) or refundTimelock, ownRefund).toByteString())
            .setDirectRefundTx(tx(txid(directTx), (1u shl 30) or (refundTimelock + 50u), ownRefund).toByteString())
            .setDirectFromCpfpRefundTx(tx(txid(nodeTx), (1u shl 30) or (refundTimelock + 50u), ownRefund).toByteString())
            .build()
    }

    private fun leaf(id: String, status: String, refundTimelock: UInt): SparkLeaf {
        val node = leafNode(id, status, refundTimelock)
        return SparkLeaf(id = id, treeID = node.treeId, valueSats = 5_000, status = status, node = node)
    }

    // ── Classification ──────────────────────────────────────────────────────

    @Test
    fun aReturnedLeafIsRenewableFrom100UpFrozenBelowAndNeverSpendableBeforeItsRenewal() {
        NativeFrost.assume()
        for (timelock in listOf(100u, 199u, 250u, 300u, 301u, 2000u)) {
            val returned = leaf("r", status = "RETURNED", refundTimelock = timelock)
            assertFalse("$timelock", returned.isSpendable)
            assertTrue("$timelock", returned.isRenewable)
            assertFalse("$timelock", returned.isFrozen)
        }
        val frozen = leaf("f", status = "RETURNED", refundTimelock = 99u)
        assertTrue(frozen.isFrozen)
        assertFalse(frozen.isRenewable)
        assertFalse(frozen.isSpendable)
        // AVAILABLE leaves keep their flags.
        val healthy = leaf("a", status = "AVAILABLE", refundTimelock = 2000u)
        assertTrue(healthy.isSpendable)
        assertFalse(healthy.isRenewable)
        val returned = leaf("r", status = "RETURNED", refundTimelock = 2000u)
        assertEquals(listOf("a"), movableLeaves(listOf(returned, healthy)).map { it.id })
    }

    @Test
    fun everyReturnedLeafFrom100UpIsARenewalCandidateOneBelow100IsStuck() {
        NativeFrost.assume()
        val leaves = listOf(
            leaf("r2000", status = "RETURNED", refundTimelock = 2000u),
            leaf("r300", status = "RETURNED", refundTimelock = 300u),
            leaf("r99", status = "RETURNED", refundTimelock = 99u),
            leaf("a2000", status = "AVAILABLE", refundTimelock = 2000u),
            leaf("a150", status = "AVAILABLE", refundTimelock = 150u),
            leaf("a50", status = "AVAILABLE", refundTimelock = 50u),
        )
        val (renewable, stuck) = renewalCandidates(leaves)
        assertEquals(listOf("r2000", "r300", "a150"), renewable.map { it.id })
        assertEquals(listOf("r99", "a50"), stuck.map { it.id })
    }

    @Test
    fun aReturnedLeafAboveTheOperatorsThresholdOf300IsRenewedByTheRefundDecrement() {
        NativeFrost.assume()
        assertTrue(decrementsRefund(leaf("r", status = "RETURNED", refundTimelock = 2000u)))
        assertTrue(decrementsRefund(leaf("r", status = "RETURNED", refundTimelock = 301u)))
        // At or below 300 the operators refuse the decrement and take the ordinary renewals.
        assertFalse(decrementsRefund(leaf("r", status = "RETURNED", refundTimelock = 300u)))
        assertFalse(decrementsRefund(leaf("r", status = "RETURNED", refundTimelock = 150u)))
        assertFalse(decrementsRefund(leaf("a", status = "AVAILABLE", refundTimelock = 2000u)))
        assertFalse(decrementsRefund(leaf("a", status = "AVAILABLE", refundTimelock = 150u)))
    }

    @Test
    fun returnedLeavesCountInTheBalanceAvailableFrom100UpFrozenBelow() {
        NativeFrost.assume()
        val returned = leafNode("returned", status = "RETURNED", refundTimelock = 2000u).toBuilder().setValue(4_096).build()
        val frozen = leafNode("frozen", status = "RETURNED", refundTimelock = 50u).toBuilder().setValue(8).build()
        val available = leafNode("available", status = "AVAILABLE", refundTimelock = 2000u).toBuilder().setValue(1_024).build()
        val locked = leafNode("locked", status = "TRANSFER_LOCKED", refundTimelock = 2000u).toBuilder().setValue(512).build()
        val summary = summarizeNodes(mapOf("returned" to returned, "frozen" to frozen, "available" to available, "locked" to locked))
        assertEquals(4_096L + 1_024L, summary.available)
        assertEquals(8L, summary.frozen)
        assertEquals(setOf("returned", "frozen", "available"), summary.leaves.map { it.id }.toSet())
    }

    @Test
    fun theRecoverySnapshotKeepsReturnedLeaves() {
        NativeFrost.assume()
        val returned = leafNode("returned", status = "RETURNED", refundTimelock = 2000u)
        val available = leafNode("available", status = "AVAILABLE", refundTimelock = 2000u)
        val snapshot = buildRecoverySnapshot(
            all = mapOf("returned" to returned, "available" to available),
            identityPublicKey = signer.identityPublicKey,
            network = "MAINNET",
        )
        assertEquals(listOf("available", "returned"), snapshot.leaves.map { it.id })
        assertEquals(listOf("AVAILABLE", "RETURNED"), snapshot.leaves.map { it.status })
    }

    // ── The refund decrement ────────────────────────────────────────────────

    @Test
    fun theDecrementReSignsAllThreeRefundsOneIntervalLowerToTheLeafsKey() {
        NativeFrost.assume()
        val node = leafNode("r", status = "RETURNED", refundTimelock = 2000u)
        val key = leafKey("r")
        val refunds = decrementedRefunds(node, signingPublicKey = key, network = network)

        val cpfp = RawTransaction.parse(refunds.cpfp.tx)
        assertEquals((1u shl 30) or 1900u, cpfp.inputs[0].sequence)
        assertArrayEquals(txid(node.nodeTx.toByteArray()), cpfp.inputs[0].previousTxid)
        assertEquals(0u, cpfp.inputs[0].previousIndex)
        assertArrayEquals(p2tr(key), cpfp.outputs[0].scriptPubKey)
        assertEquals(5_000uL, cpfp.outputs[0].value)

        val directRefund = refunds.direct ?: throw AssertionError("no direct refund")
        val direct = RawTransaction.parse(directRefund.tx)
        assertEquals((1u shl 30) or 1950u, direct.inputs[0].sequence)
        assertArrayEquals(txid(node.directTx.toByteArray()), direct.inputs[0].previousTxid)
        assertArrayEquals(p2tr(key), direct.outputs[0].scriptPubKey)
        assertEquals(4_045uL - 955uL, direct.outputs[0].value)

        val directFromCpfpRefund = refunds.directFromCpfp ?: throw AssertionError("no direct-from-CPFP refund")
        val directFromCpfp = RawTransaction.parse(directFromCpfpRefund.tx)
        assertEquals((1u shl 30) or 1950u, directFromCpfp.inputs[0].sequence)
        assertArrayEquals(txid(node.nodeTx.toByteArray()), directFromCpfp.inputs[0].previousTxid)
        assertEquals(5_000uL - 955uL, directFromCpfp.outputs[0].value)

        for (refund in listOf(refunds.cpfp, directRefund, directFromCpfpRefund)) {
            assertEquals(32, refund.sighash.size)
        }
    }

    @Test
    fun aRefundTimelockOffTheIntervalIsRoundedDownBeforeTheDecrementAsTheReferenceSdkDoes() {
        NativeFrost.assume()
        // transaction-construction.test.ts: "normalizes a non-aligned sequence before decrementing".
        val node = leafNode("r", status = "RETURNED", refundTimelock = 550u)
        val refunds = decrementedRefunds(node, signingPublicKey = leafKey("r"), network = network)
        assertEquals((1u shl 30) or 400u, RawTransaction.parse(refunds.cpfp.tx).inputs[0].sequence)
        val direct = refunds.direct ?: throw AssertionError("no direct refund")
        assertEquals((1u shl 30) or 450u, RawTransaction.parse(direct.tx).inputs[0].sequence)
    }

    @Test
    fun theDecrementSignsADirectRefundOnlyForALeafThatHoldsOneAsTheOperatorsRequire() {
        NativeFrost.assume()
        val key = leafKey("r")
        val bare = leafNode("r", status = "RETURNED", refundTimelock = 2000u).toBuilder()
            .setDirectRefundTx(ByteString.EMPTY)
            .setDirectFromCpfpRefundTx(ByteString.EMPTY)
            .build()
        val bareRefunds = decrementedRefunds(bare, signingPublicKey = key, network = network)
        assertNull(bareRefunds.direct)
        assertNull(bareRefunds.directFromCpfp)

        // A direct refund needs the direct node transaction it spends.
        val noDirectNode = leafNode("r", status = "RETURNED", refundTimelock = 2000u).toBuilder()
            .setDirectTx(ByteString.EMPTY)
            .build()
        val noDirectNodeRefunds = decrementedRefunds(noDirectNode, signingPublicKey = key, network = network)
        assertNull(noDirectNodeRefunds.direct)
        assertNotNull(noDirectNodeRefunds.directFromCpfp)

        // The operators reject a direct refund for a zero-timelock node.
        val zeroNodeTx = tx(bytes(0xAB, 32), 1u shl 30, listOf(RawTransaction.Output(5_000uL, p2tr(verifyingKey))))
        val zeroNode = leafNode("r", status = "RETURNED", refundTimelock = 2000u).toBuilder()
            .setNodeTx(zeroNodeTx.toByteString())
            .build()
        val zeroNodeRefunds = decrementedRefunds(zeroNode, signingPublicKey = key, network = network)
        assertNull(zeroNodeRefunds.direct)
    }

    @Test
    fun aRenewalCountsOnlyWhenTheOperatorsAnswerTheArmItAskedForWithTheRenewedNode() {
        val withNode = Spark.TreeNode.newBuilder().setId("leaf").build()
        fun answer(build: Spark.RenewLeafResponse.Builder.() -> Unit): Spark.RenewLeafResponse = Spark.RenewLeafResponse.newBuilder().apply(build).build()

        var request = Spark.RenewLeafRequest.newBuilder()
            .setDecrementRefundTimelockSigningJob(Spark.DecrementRefundTimelockSigningJob.getDefaultInstance())
            .build()
        assertTrue(
            renewalIsAnswered(
                request,
                answer { setDecrementRefundTimelockResult(Spark.DecrementRefundTimelockResult.newBuilder().setNode(withNode)) },
            ),
        )
        assertFalse(
            renewalIsAnswered(request, answer { setDecrementRefundTimelockResult(Spark.DecrementRefundTimelockResult.getDefaultInstance()) }),
        )
        assertFalse(
            renewalIsAnswered(request, answer { setRenewRefundTimelockResult(Spark.RenewRefundTimelockResult.newBuilder().setNode(withNode)) }),
        )
        // An answer with no result at all.
        assertFalse(renewalIsAnswered(request, Spark.RenewLeafResponse.getDefaultInstance()))

        request = request.toBuilder().setRenewRefundTimelockSigningJob(Spark.RenewRefundTimelockSigningJob.getDefaultInstance()).build()
        assertTrue(
            renewalIsAnswered(request, answer { setRenewRefundTimelockResult(Spark.RenewRefundTimelockResult.newBuilder().setNode(withNode)) }),
        )
        assertFalse(
            renewalIsAnswered(request, answer { setRenewRefundTimelockResult(Spark.RenewRefundTimelockResult.getDefaultInstance()) }),
        )
        request = request.toBuilder().setRenewNodeTimelockSigningJob(Spark.RenewNodeTimelockSigningJob.getDefaultInstance()).build()
        assertTrue(
            renewalIsAnswered(request, answer { setRenewNodeTimelockResult(Spark.RenewNodeTimelockResult.newBuilder().setNode(withNode)) }),
        )
        assertFalse(
            renewalIsAnswered(
                request,
                answer { setRenewNodeZeroTimelockResult(Spark.RenewNodeZeroTimelockResult.newBuilder().setNode(withNode)) },
            ),
        )
        request = request.toBuilder().setRenewNodeZeroTimelockSigningJob(Spark.RenewNodeZeroTimelockSigningJob.getDefaultInstance()).build()
        assertTrue(
            renewalIsAnswered(
                request,
                answer { setRenewNodeZeroTimelockResult(Spark.RenewNodeZeroTimelockResult.newBuilder().setNode(withNode)) },
            ),
        )
        assertFalse(
            renewalIsAnswered(
                Spark.RenewLeafRequest.getDefaultInstance(),
                answer { setRenewNodeZeroTimelockResult(Spark.RenewNodeZeroTimelockResult.newBuilder().setNode(withNode)) },
            ),
        )
    }

    // ── Against an operator ─────────────────────────────────────────────────

    @Test
    fun spendPathsRenewReturnedLeavesTheDecrementAbove300TheOrdinaryRenewalAtOrBelowIt(): Unit = runBlocking {
        NativeFrost.assume()
        // The decrement keeps the node transactions, so it must not fetch this parent.
        val high = leafNode("returned-high", status = "RETURNED", refundTimelock = 2000u).toBuilder()
            .setParentNodeId("parent-of-high")
            .build()

        val parent = Spark.TreeNode.newBuilder()
            .setId("parent")
            .setStatus("SPLITTED")
            .setNodeTx(
                tx(
                    bytes(0xCD, 32),
                    1u shl 30,
                    listOf(RawTransaction.Output(3_000uL, p2tr(otherKey)), RawTransaction.Output(5_000uL, p2tr(verifyingKey))),
                ).toByteString(),
            )
            .build()
        val low = leafNode("returned-low", status = "RETURNED", refundTimelock = 250u).toBuilder()
            .setParentNodeId(parent.id)
            .setVout(1)
            .build()
        val healthy = leafNode("healthy", status = "AVAILABLE", refundTimelock = 2000u)

        val state = FakeOperatorState { false }
        state.setNodes(listOf(high, parent, low, healthy))
        val (balance, spendable) = withFakeOperator(state) { wallet ->
            wallet.getBalance().satsBalance to wallet.getSpendableLeaves()
        }

        // Before the renewal the RETURNED sats are in the balance, as spendable once renewed.
        assertEquals(15_000L, balance.available)
        assertEquals(0L, balance.frozen)
        assertEquals(setOf("returned-high", "returned-low", "healthy"), spendable.map { it.id }.toSet())
        assertTrue(spendable.all { it.status == "AVAILABLE" })

        val nodeQueries = state.nodeQueries
        val ownerQueries = nodeQueries.filter { !it.ownerIdentityPubkey.isEmpty }
        assertTrue(ownerQueries.isNotEmpty())
        val walletStatuses = listOf(Spark.TreeNodeStatus.TREE_NODE_STATUS_AVAILABLE, Spark.TreeNodeStatus.TREE_NODE_STATUS_RETURNED)
        assertTrue(ownerQueries.all { it.statusesList == walletStatuses })
        assertEquals(listOf(listOf("parent")), nodeQueries.filter { it.ownerIdentityPubkey.isEmpty }.map { it.nodeIds.nodeIdsList })

        val renewals = state.renewals
        assertEquals(2, renewals.size)
        val decrement = renewals.first { it.request.leafId == "returned-high" }
        assertEquals(RawTransaction.parse(high.refundTx.toByteArray()).txidHex, decrement.idempotencyKey)
        assertEquals(SigningJobsCase.DECREMENT_REFUND_TIMELOCK_SIGNING_JOB, decrement.request.signingJobsCase)
        val job = decrement.request.decrementRefundTimelockSigningJob
        assertEquals((1u shl 30) or 1900u, parse(job.refundTxSigningJob.rawTx).inputs[0].sequence)
        assertEquals((1u shl 30) or 1950u, parse(job.directRefundTxSigningJob.rawTx).inputs[0].sequence)
        assertEquals((1u shl 30) or 1950u, parse(job.directFromCpfpRefundTxSigningJob.rawTx).inputs[0].sequence)
        for (signed in listOf(job.refundTxSigningJob, job.directRefundTxSigningJob, job.directFromCpfpRefundTxSigningJob)) {
            assertArrayEquals(leafKey("returned-high"), signed.signingPublicKey.toByteArray())
            assertFalse(signed.userSignature.isEmpty)
        }

        val ordinary = renewals.first { it.request.leafId == "returned-low" }
        assertEquals(RawTransaction.parse(low.refundTx.toByteArray()).txidHex, ordinary.idempotencyKey)
        assertEquals(SigningJobsCase.RENEW_REFUND_TIMELOCK_SIGNING_JOB, ordinary.request.signingJobsCase)
        val renewedRefund = parse(ordinary.request.renewRefundTimelockSigningJob.refundTxSigningJob.rawTx)
        assertEquals(2000u, renewedRefund.inputs[0].sequence and 0xFFFFu)

        // One operator commitment per signed transaction: three refunds for the decrement; the node
        // pair and three refunds for the refund renewal.
        val commitmentCounts = state.commitmentRequests.associate { it.nodeIdsList.joinToString(",") to it.count }
        assertEquals(mapOf("returned-high" to 3, "returned-low" to 5), commitmentCounts)
    }
}
