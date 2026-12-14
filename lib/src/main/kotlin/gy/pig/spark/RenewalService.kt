package gy.pig.spark

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import spark.Spark
import spark.Spark.RenewLeafRequest.SigningJobsCase
import spark.Spark.RenewLeafResponse.RenewResultCase
import uniffi.spark_frost.NodeTxPairResult
import uniffi.spark_frost.RefundTxTrioResult
import uniffi.spark_frost.TransactionResult
import uniffi.spark_frost.getPublicKeyBytes
import uniffi.spark_frost.getTaprootPubkey

/**
 * Leaf timelock renewal — direct port of the Swift SDK's `RenewalService.swift`.
 *
 * Spark leaves age: each transfer decrements the refund timelock by 100 and at the
 * floor the coordinator refuses to move them — sends, swaps, and withdrawals of those
 * sats all fail until renewal. The TS SDK renews automatically during operations;
 * this is the Kotlin equivalent, ported from its leaf-manager/transfer flows.
 */

/** Fresh refund txs are minted with this timelock (matches JS INITIAL_TIMELOCK). */
private const val RENEWAL_INITIAL_SEQUENCE: UInt = 2000u

/**
 * Renew when the refund timelock drops below this — prevents it going under 100 after
 * the next transfer, which would freeze the leaf and interfere with watchtowers
 * (matches JS doesTxnNeedRenewed).
 */
internal const val RENEWAL_THRESHOLD: UInt = 200u

/**
 * The operators' own renewal threshold, which decides how a RETURNED leaf is renewed: above this
 * refund timelock only by re-signing its refunds one interval lower (the decrement arm); at or
 * below it they refuse the decrement and take the ordinary renewals (the reference SDK's
 * `OPERATOR_RENEW_TIMELOCK_THRESHOLD`).
 */
internal const val RETURNED_LEAF_DECREMENT_THRESHOLD: UInt = 300u

/**
 * The status of a leaf whose outbound Lightning send was returned. The wallet still owns it, but
 * the HTLC refund signed for that send stays valid, so the leaf cannot move until a renewal
 * re-signs its refunds below that one.
 */
internal const val RETURNED_LEAF_STATUS: String = "RETURNED"

/**
 * Remaining refund-tx timelock in blocks. Below 200 the leaf must be renewed before it can move;
 * below 100 the coordinator will not renew it either (frozen).
 */
public val SparkLeaf.refundTimelockBlocks: UInt
    get() {
        // Missing or unparseable refund tx → 0 ("exhausted"): never spent, renewal attempted and
        // its failure reported per leaf instead of crashing the caller.
        val refundTx = node?.refundTx?.toByteArray() ?: return 0u
        return try {
            parseSequenceFromRawTx(refundTx) and 0xFFFFu
        } catch (_: SparkError) {
            0u
        }
    }

/**
 * Whether the leaf can be transferred, paid or exited right now without a renewal: it is not
 * RETURNED, and its refund timelock, rounded down to the 100-block interval, is above the floor the
 * coordinator enforces — at least 200. Leaves at 100…199 and RETURNED leaves are renewable
 * ([isRenewable]); [getSpendableLeaves] renews them first.
 */
public val SparkLeaf.isSpendable: Boolean
    get() = !isReturned && isTransferableRefundTimelock(refundTimelockBlocks)

/**
 * Whether the coordinator will renew this leaf's timelocks: a refund timelock in [100, 200), or a
 * RETURNED leaf (from a returned Lightning send) at 100 or above. A leaf below 100 is frozen: only
 * a unilateral exit can recover it.
 */
public val SparkLeaf.isRenewable: Boolean
    get() {
        val timelock = refundTimelockBlocks
        return timelock >= SPARK_TIME_LOCK_INTERVAL.toUInt() && (isReturned || timelock < RENEWAL_THRESHOLD)
    }

/**
 * Whether the leaf came back from an outbound Lightning send that was returned (status RETURNED).
 * The wallet owns it, but it cannot move until a renewal re-signs its refunds below the HTLC refund
 * that send left behind.
 */
internal val SparkLeaf.isReturned: Boolean
    get() = status == RETURNED_LEAF_STATUS

/**
 * Whether the leaf is frozen: its refund timelock is below 100, the minimum the coordinator
 * renews, and it is too low to move, so only a unilateral on-chain exit can recover it. A leaf at
 * exactly 100 is renewable, not frozen. Leaves only get here through SDKs that decremented
 * timelocks without renewing.
 */
public val SparkLeaf.isFrozen: Boolean
    get() = refundTimelockBlocks < SPARK_TIME_LOCK_INTERVAL.toUInt()

/**
 * Outcome of a renewal sweep. Renewals are per-leaf and best-effort: one failing leaf
 * never aborts the rest.
 */
public data class SparkLeafRenewal(
    val checked: Int,
    val renewed: Int,
    /** "leafId: error" for each leaf that could not be renewed. */
    val failures: List<String>,
)

/**
 * Renew every leaf whose refund timelock has run low (< 200 blocks), and every RETURNED leaf. A
 * RETURNED leaf, from a Lightning send that was returned, cannot move at all until it is renewed.
 *
 * Four protocol variants, chosen per leaf like the TS SDK does ([decrementsRefund],
 * [renewalVariant]):
 * - a RETURNED leaf whose refund timelock is above 300 → decrement_refund_timelock (re-signs its
 *   refunds one interval lower, below the returned send's HTLC refund; node txs unchanged)
 * - node timelock == 0, or a final node sequence → renew_node_zero_timelock (L1-deposit roots)
 * - node timelock < 200 → renew_node_timelock (splices in a zero-timelock
 *   "split node", resets node+refund to 2000)
 * - otherwise → renew_refund_timelock (decrements node by 100, resets refund to 2000)
 */
public suspend fun SparkWallet.renewExhaustedLeaves(): SparkLeafRenewal = spendLock.withLock {
    renewExhaustedLeavesLocked()
}

/** Unlocked renewal pass for callers already holding [SparkWallet.spendLock]. */
internal suspend fun SparkWallet.renewExhaustedLeavesLocked(): SparkLeafRenewal = renewLeaves(getLeaves())

/**
 * Renew the renewable leaves among [leaves] ([SparkLeaf.isRenewable]) and report the ones below
 * the renewal minimum as failures. Each renewal is independent: one failing leaf never stops the
 * others.
 */
internal suspend fun SparkWallet.renewLeaves(leaves: List<SparkLeaf>): SparkLeafRenewal {
    val (needing, stuck) = renewalCandidates(leaves)
    // The coordinator refuses to renew a leaf whose refund timelock is already below one
    // interval (100 blocks); report those without a round trip.
    val failures = stuck.mapTo(mutableListOf()) {
        "${it.id}: refund timelock ${it.refundTimelockBlocks} is below the coordinator's renewal minimum of " +
            "$SPARK_TIME_LOCK_INTERVAL; only a unilateral exit can recover it"
    }
    if (needing.isEmpty()) {
        return SparkLeafRenewal(checked = leaves.size, renewed = 0, failures = failures)
    }

    // Parents provide the prev-out context for the new node txs; a refund decrement keeps the
    // leaf's node txs and needs none.
    val parentIds = needing.mapNotNull { leaf ->
        val node = leaf.node ?: return@mapNotNull null
        if (!decrementsRefund(leaf) && node.hasParentNodeId() && node.parentNodeId.isNotEmpty()) node.parentNodeId else null
    }.toSortedSet()
    val parents = mutableMapOf<String, Spark.TreeNode>()
    if (parentIds.isNotEmpty()) {
        val stub = getCoordinatorStub()
        for (batch in parentIds.toList().chunked(NODE_PAGE_SIZE.toInt())) {
            val request = Spark.QueryNodesRequest.newBuilder()
                .setNodeIds(Spark.TreeNodeIds.newBuilder().addAllNodeIds(batch).build())
                .build()
            val response = stub.queryNodes(request)
            parents.putAll(response.nodesMap)
        }
    }

    var renewed = 0
    for (leaf in needing) {
        val node = leaf.node
        if (node == null) {
            failures.add("${leaf.id}: missing node data")
            continue
        }
        try {
            if (decrementsRefund(leaf)) decrementRefundTimelock(node) else renewLeaf(node, parents)
            renewed++
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failures.add("${leaf.id}: $t")
        }
    }
    return SparkLeafRenewal(checked = leaves.size, renewed = renewed, failures = failures)
}

/** Result of [renewalCandidates]. */
internal data class RenewalCandidates(val renewable: List<SparkLeaf>, val stuck: List<SparkLeaf>)

/**
 * Split leaves into those the coordinator will renew ([SparkLeaf.isRenewable]: refund timelock in
 * [100, 200), or RETURNED at 100 or above) and those it will not (below 100), which only a
 * unilateral exit can recover. Healthy AVAILABLE leaves are in neither.
 */
internal fun renewalCandidates(leaves: List<SparkLeaf>): RenewalCandidates {
    val renewable = mutableListOf<SparkLeaf>()
    val stuck = mutableListOf<SparkLeaf>()
    for (leaf in leaves) {
        if (leaf.isRenewable) {
            renewable.add(leaf)
        } else if (leaf.isFrozen) {
            stuck.add(leaf)
        }
    }
    return RenewalCandidates(renewable, stuck)
}

/**
 * Whether a leaf is renewed by the refund decrement: a RETURNED leaf whose refund timelock is above
 * the operators' threshold (300). At or below it a RETURNED leaf takes the ordinary variants
 * ([renewalVariant]), as the reference SDK's `checkRenewLeaves` does.
 */
internal fun decrementsRefund(leaf: SparkLeaf): Boolean = leaf.isReturned && leaf.refundTimelockBlocks > RETURNED_LEAF_DECREMENT_THRESHOLD

/** The renewal the coordinator accepts for a leaf. */
internal enum class RenewalVariant {
    ZERO_TIMELOCK,
    NODE_TIMELOCK,
    REFUND_TIMELOCK,
}

/**
 * The renewal the coordinator accepts for a leaf, from its node transaction's sequence:
 * zero-timelock renewal for a node timelock of 0 or a final (timelock-disabled, bit 31) sequence —
 * a legacy deposit root's, which cannot be decremented (`validateRenewZeroTimelock`) — node
 * renewal below 200, refund renewal otherwise.
 */
internal fun renewalVariant(nodeSequence: UInt): RenewalVariant {
    val timelockDisabled = nodeSequence and (1u shl 31) != 0u
    val nodeTimelock = nodeSequence and 0xFFFFu
    return when {
        nodeTimelock == 0u || timelockDisabled -> RenewalVariant.ZERO_TIMELOCK
        nodeTimelock < RENEWAL_THRESHOLD -> RenewalVariant.NODE_TIMELOCK
        else -> RenewalVariant.REFUND_TIMELOCK
    }
}

private suspend fun SparkWallet.renewLeaf(node: Spark.TreeNode, parents: Map<String, Spark.TreeNode>) {
    val variant = renewalVariant(parseSequenceFromRawTx(node.nodeTx.toByteArray()))
    if (variant == RenewalVariant.ZERO_TIMELOCK) {
        renewZeroTimelockNode(node)
        return
    }
    val parent = (if (node.hasParentNodeId()) parents[node.parentNodeId] else null)
        ?: throw SparkError.InvalidResponse("Parent node ${node.parentNodeId} not found for leaf ${node.id}")
    if (variant == RenewalVariant.NODE_TIMELOCK) {
        renewNodeTimelock(node, parent)
    } else {
        renewRefundTimelock(node, parent)
    }
}

// ── Variants ────────────────────────────────────────────────────────────────

/** Refund-only renewal: new node tx with timelock −100, fresh refunds at 2000. */
private suspend fun SparkWallet.renewRefundTimelock(node: Spark.TreeNode, parent: Spark.TreeNode) {
    val context = RenewalContext(node, signer)
    val jobs = try {
        val txs = refundRenewalTransactions(node, parent, context.signingPublicKey, config)

        // Order defines which SO commitment each job consumes.
        val specs = mutableListOf(
            RenewalSigningSpec("node", txs.node.cpfp),
            RenewalSigningSpec("directNode", txs.node.direct),
            RenewalSigningSpec("cpfp", txs.refunds.cpfpRefund),
        )
        txs.refunds.directRefund?.let { specs.add(RenewalSigningSpec("direct", it)) }
        specs.add(RenewalSigningSpec("directFromCpfp", txs.refunds.directFromCpfpRefund))

        signRenewalJobs(specs, context)
    } finally {
        context.zero()
    }

    val renewJob = Spark.RenewRefundTimelockSigningJob.newBuilder()
        .setNodeTxSigningJob(jobs.getValue("node"))
        .setRefundTxSigningJob(jobs.getValue("cpfp"))
        .setDirectNodeTxSigningJob(jobs.getValue("directNode"))
        .setDirectFromCpfpRefundTxSigningJob(jobs.getValue("directFromCpfp"))
    jobs["direct"]?.let { renewJob.setDirectRefundTxSigningJob(it) }

    val request = Spark.RenewLeafRequest.newBuilder()
        .setLeafId(node.id)
        .setRenewRefundTimelockSigningJob(renewJob.build())
        .build()
    submitRenewal(request, node)
}

/**
 * Full node renewal: zero-timelock "split node" spliced above a fresh node tx at
 * 2000, refunds reset to 2000.
 */
private suspend fun SparkWallet.renewNodeTimelock(node: Spark.TreeNode, parent: Spark.TreeNode) {
    val context = RenewalContext(node, signer)
    val jobs = try {
        val txs = nodeRenewalTransactions(node, parent, context.signingPublicKey, config)
        val split = txs.split ?: throw SparkError.InvalidResponse("Node renewal for leaf ${node.id} built no split node")

        val specs = mutableListOf(
            RenewalSigningSpec("split", split.cpfp),
            RenewalSigningSpec("directSplit", split.direct),
            RenewalSigningSpec("node", txs.node.cpfp),
            RenewalSigningSpec("directNode", txs.node.direct),
            RenewalSigningSpec("cpfp", txs.refunds.cpfpRefund),
        )
        txs.refunds.directRefund?.let { specs.add(RenewalSigningSpec("direct", it)) }
        specs.add(RenewalSigningSpec("directFromCpfp", txs.refunds.directFromCpfpRefund))

        signRenewalJobs(specs, context)
    } finally {
        context.zero()
    }

    val renewJob = Spark.RenewNodeTimelockSigningJob.newBuilder()
        .setSplitNodeTxSigningJob(jobs.getValue("split"))
        .setSplitNodeDirectTxSigningJob(jobs.getValue("directSplit"))
        .setNodeTxSigningJob(jobs.getValue("node"))
        .setRefundTxSigningJob(jobs.getValue("cpfp"))
        .setDirectNodeTxSigningJob(jobs.getValue("directNode"))
        .setDirectFromCpfpRefundTxSigningJob(jobs.getValue("directFromCpfp"))
    jobs["direct"]?.let { renewJob.setDirectRefundTxSigningJob(it) }

    val request = Spark.RenewLeafRequest.newBuilder()
        .setLeafId(node.id)
        .setRenewNodeTimelockSigningJob(renewJob.build())
        .build()
    submitRenewal(request, node)
}

/**
 * Zero-node renewal: the node tx is at timelock 0 (L1-deposit roots) — appends
 * another zero-timelock node and resets the refunds.
 */
private suspend fun SparkWallet.renewZeroTimelockNode(node: Spark.TreeNode) {
    val context = RenewalContext(node, signer)
    val jobs = try {
        val txs = zeroTimelockRenewalTransactions(node, context.signingPublicKey, config)

        val specs = listOf(
            RenewalSigningSpec("node", txs.node.cpfp),
            RenewalSigningSpec("directNode", txs.node.direct),
            RenewalSigningSpec("cpfp", txs.refunds.cpfpRefund),
            RenewalSigningSpec("directFromCpfp", txs.refunds.directFromCpfpRefund),
        )

        signRenewalJobs(specs, context)
    } finally {
        context.zero()
    }

    val renewJob = Spark.RenewNodeZeroTimelockSigningJob.newBuilder()
        .setNodeTxSigningJob(jobs.getValue("node"))
        .setRefundTxSigningJob(jobs.getValue("cpfp"))
        .setDirectNodeTxSigningJob(jobs.getValue("directNode"))
        .setDirectFromCpfpRefundTxSigningJob(jobs.getValue("directFromCpfp"))
        .build()

    val request = Spark.RenewLeafRequest.newBuilder()
        .setLeafId(node.id)
        .setRenewNodeZeroTimelockSigningJob(renewJob)
        .build()
    submitRenewal(request, node)
}

/**
 * Refund decrement, for a RETURNED leaf above the operators' threshold: its refunds re-signed to
 * the wallet's own key one interval below the current refund, which puts them below the HTLC
 * refund the returned Lightning send left behind. The node transactions stay as they are.
 */
private suspend fun SparkWallet.decrementRefundTimelock(node: Spark.TreeNode) {
    val context = RenewalContext(node, signer)
    val jobs = try {
        val refunds = decrementedRefunds(node, context.signingPublicKey, config.network.networkString)

        val specs = mutableListOf(RenewalSigningSpec("cpfp", refunds.cpfp))
        refunds.direct?.let { specs.add(RenewalSigningSpec("direct", it)) }
        refunds.directFromCpfp?.let { specs.add(RenewalSigningSpec("directFromCpfp", it)) }

        signRenewalJobs(specs, context)
    } finally {
        context.zero()
    }
    val cpfpJob = jobs["cpfp"] ?: throw SparkError.InvalidResponse("Refund decrement for leaf ${node.id} signed no refund")

    val decrementJob = Spark.DecrementRefundTimelockSigningJob.newBuilder().setRefundTxSigningJob(cpfpJob)
    jobs["direct"]?.let { decrementJob.setDirectRefundTxSigningJob(it) }
    jobs["directFromCpfp"]?.let { decrementJob.setDirectFromCpfpRefundTxSigningJob(it) }

    val request = Spark.RenewLeafRequest.newBuilder()
        .setLeafId(node.id)
        .setDecrementRefundTimelockSigningJob(decrementJob.build())
        .build()
    submitRenewal(request, node)
}

// ── Renewal transactions (what the operators rebuild, renew_leaf_handler.go) ──

/** The transactions of one renewal: the split node (node renewal only), the new node pair and its refunds. */
internal class RenewalTransactions(val split: NodeTxPairResult?, val node: NodeTxPairResult, val refunds: RefundTxTrioResult)

/**
 * The P2TR address a leaf's node transaction pays: the leaf's verifying key with the BIP-86
 * key-path tweak (`P2TRScriptFromPubKey(leaf.VerifyingPubkey)` on the operators).
 */
internal fun leafNodeAddress(verifyingKey: ByteArray, network: SparkNetwork): String {
    val tweaked = getTaprootPubkey(verifyingKey)
    if (tweaked.size != 33) {
        throw SparkError.InvalidResponse("Unexpected taproot key length ${tweaked.size}")
    }
    return BitcoinAddress.p2trAddress(scriptPubKey = byteArrayOf(0x51, 0x20) + tweaked.copyOfRange(1, 33), network = network)
}

/**
 * Refund renewal: a new node transaction spending the parent's output `node.vout` at the node
 * timelock minus 100, paying the leaf's node address, and fresh refunds at 2000.
 */
internal fun refundRenewalTransactions(node: Spark.TreeNode, parent: Spark.TreeNode, signingPublicKey: ByteArray, config: SparkConfig,): RenewalTransactions {
    val nodeSequence = parseSequenceFromRawTx(node.nodeTx.toByteArray())
    val bit30 = nodeSequence and (1u shl 30)
    val nodeTimelock = nodeSequence and 0xFFFFu
    if (nodeTimelock < SPARK_TIME_LOCK_INTERVAL.toUInt()) {
        throw SparkError.LeafTimelockExhausted("Node timelock $nodeTimelock too low for refund renewal")
    }
    val newNodeSequence = bit30 or (nodeTimelock - SPARK_TIME_LOCK_INTERVAL.toUInt())
    val nodePair = nodeTxPair(
        parentTx = parent.nodeTx.toByteArray(),
        vout = node.vout.toUInt(),
        address = leafNodeAddress(node.verifyingPublicKey.toByteArray(), config.network),
        sequence = newNodeSequence,
        directSequence = newNodeSequence + SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
    )
    return RenewalTransactions(split = null, node = nodePair, refunds = initialRefunds(nodePair, signingPublicKey, config))
}

/**
 * Node renewal: a zero-timelock split node spending the parent's output `node.vout`, a new node
 * transaction at 2000 spending it, both paying the leaf's node address, and fresh refunds at 2000.
 */
internal fun nodeRenewalTransactions(node: Spark.TreeNode, parent: Spark.TreeNode, signingPublicKey: ByteArray, config: SparkConfig,): RenewalTransactions {
    val address = leafNodeAddress(node.verifyingPublicKey.toByteArray(), config.network)
    val splitPair = nodeTxPair(
        parentTx = parent.nodeTx.toByteArray(),
        vout = node.vout.toUInt(),
        address = address,
        sequence = 0u,
        directSequence = SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
    )
    val nodePair = nodeTxPair(
        parentTx = splitPair.cpfp.tx,
        vout = 0u,
        address = address,
        sequence = RENEWAL_INITIAL_SEQUENCE,
        directSequence = RENEWAL_INITIAL_SEQUENCE + SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
    )
    return RenewalTransactions(split = splitPair, node = nodePair, refunds = initialRefunds(nodePair, signingPublicKey, config))
}

/**
 * Zero-timelock renewal: another zero-timelock node spending the leaf's own node transaction
 * (output 0), and fresh refunds at 2000 without a direct refund.
 */
internal fun zeroTimelockRenewalTransactions(node: Spark.TreeNode, signingPublicKey: ByteArray, config: SparkConfig): RenewalTransactions {
    val nodePair = nodeTxPair(
        parentTx = node.nodeTx.toByteArray(),
        vout = 0u,
        address = leafNodeAddress(node.verifyingPublicKey.toByteArray(), config.network),
        sequence = 0u,
        directSequence = SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
    )
    // Zero-timelock node → no direct node context for the refunds.
    val refunds = refundTxTrio(
        cpfpNodeTx = nodePair.cpfp.tx,
        directNodeTx = null,
        receivingPubkey = signingPublicKey,
        network = config.network.networkString,
        sequence = RENEWAL_INITIAL_SEQUENCE,
        directSequence = RENEWAL_INITIAL_SEQUENCE + SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
    )
    return RenewalTransactions(split = null, node = nodePair, refunds = refunds)
}

/** The refunds a RETURNED leaf's refund decrement signs. */
internal class DecrementedRefunds(val cpfp: TransactionResult, val direct: TransactionResult?, val directFromCpfp: TransactionResult?)

/**
 * The refunds of a refund decrement, as the reference SDK builds them
 * (`createDecrementRefundSigningJobs`): spending the leaf's own node transactions at the next
 * sequences ([computeNextSequences]: the refund timelock rounded down to the interval, minus 100,
 * and the direct refunds 50 above), paying the leaf's signing key. The operators require each
 * direct job exactly when the leaf holds that refund: the direct refund comes only with a leaf that
 * has one and a direct node transaction (never for a zero-timelock node), and the direct-from-CPFP
 * refund only with a leaf that has one.
 */
internal fun decrementedRefunds(node: Spark.TreeNode, signingPublicKey: ByteArray, network: String): DecrementedRefunds {
    val directNodeTx = if (node.directRefundTx.isEmpty) null else directNodeTxForRefund(node)
    val (cpfpSequence, directSequence) = computeNextSequences(node.refundTx.toByteArray())
    val refunds = refundTxTrio(
        cpfpNodeTx = node.nodeTx.toByteArray(),
        directNodeTx = directNodeTx,
        receivingPubkey = signingPublicKey,
        network = network,
        sequence = cpfpSequence,
        directSequence = directSequence,
    )
    return DecrementedRefunds(
        cpfp = refunds.cpfpRefund,
        direct = if (directNodeTx == null) null else refunds.directRefund,
        directFromCpfp = if (node.directFromCpfpRefundTx.isEmpty) null else refunds.directFromCpfpRefund,
    )
}

/** Refunds at the initial timelock (2000) spending a renewed node pair. */
private fun initialRefunds(nodePair: NodeTxPairResult, signingPublicKey: ByteArray, config: SparkConfig): RefundTxTrioResult = refundTxTrio(
    cpfpNodeTx = nodePair.cpfp.tx,
    directNodeTx = nodePair.direct.tx,
    receivingPubkey = signingPublicKey,
    network = config.network.networkString,
    sequence = RENEWAL_INITIAL_SEQUENCE,
    directSequence = RENEWAL_INITIAL_SEQUENCE + SPARK_DIRECT_TIMELOCK_OFFSET.toUInt(),
)

// ── Shared plumbing ─────────────────────────────────────────────────────────

/** One transaction of a renewal to FROST-sign, and the slot of the request its job fills. */
private class RenewalSigningSpec(val slot: String, val tx: TransactionResult)

private class RenewalContext(node: Spark.TreeNode, private val signer: SparkSignerProtocol) {
    val leafId: String = node.id
    val signingKey: ByteArray = signer.deriveLeafSigningKey(node.id)
    val signingPublicKey: ByteArray = getPublicKeyBytes(signingKey, true)
    val verifyingKey: ByteArray = node.verifyingPublicKey.toByteArray()

    fun zero() {
        signer.zeroIfOwned(signingKey)
    }
}

/** Fetch one SO commitment per job (indexed by position) and FROST-sign. */
private suspend fun SparkWallet.signRenewalJobs(specs: List<RenewalSigningSpec>, context: RenewalContext,): Map<String, Spark.UserSignedTxSigningJob> {
    val stub = getCoordinatorStub()
    val commitmentsRequest = Spark.GetSigningCommitmentsRequest.newBuilder()
        .addNodeIds(context.leafId)
        .setCount(specs.size)
        .build()
    val commitmentsResponse = stub.getSigningCommitments(commitmentsRequest)
    val allCommitments = commitmentsResponse.signingCommitmentsList
    if (allCommitments.size < specs.size) {
        throw SparkError.InvalidResponse(
            "Got ${allCommitments.size} signing commitments, need ${specs.size}"
        )
    }

    val jobs = mutableMapOf<String, Spark.UserSignedTxSigningJob>()
    for ((index, spec) in specs.withIndex()) {
        jobs[spec.slot] = FrostSigningHelper.buildSigningJob(
            leafID = context.leafId,
            signingKey = context.signingKey,
            verifyingKey = context.verifyingKey,
            rawTx = spec.tx.tx,
            sighash = spec.tx.sighash,
            soCommitments = allCommitments[index].signingNonceCommitmentsMap,
        )
    }
    return jobs
}

/**
 * Submits a renewal under the idempotency key [renewalIdempotencyKey], so the transport's retry
 * of a renewal the operators already applied gets their answer instead of failing.
 */
private suspend fun SparkWallet.submitRenewal(request: Spark.RenewLeafRequest, renewing: Spark.TreeNode) {
    val stub = getCoordinatorStubWithIdempotency(renewalIdempotencyKey(renewing))
    val response = stub.renewLeaf(request)
    if (!renewalIsAnswered(request, response)) {
        throw SparkError.InvalidResponse("renew_leaf answered leaf ${renewing.id} with no renewed node for the renewal it asked for")
    }
}

/**
 * Whether [response] answers the renewal [request] asked for and carries the renewed node, as the
 * reference SDK requires of every renewal before it uses the leaf again.
 */
internal fun renewalIsAnswered(request: Spark.RenewLeafRequest, response: Spark.RenewLeafResponse): Boolean = when (request.signingJobsCase) {
    SigningJobsCase.RENEW_REFUND_TIMELOCK_SIGNING_JOB ->
        response.renewResultCase == RenewResultCase.RENEW_REFUND_TIMELOCK_RESULT && response.renewRefundTimelockResult.hasNode()
    SigningJobsCase.RENEW_NODE_TIMELOCK_SIGNING_JOB ->
        response.renewResultCase == RenewResultCase.RENEW_NODE_TIMELOCK_RESULT && response.renewNodeTimelockResult.hasNode()
    SigningJobsCase.RENEW_NODE_ZERO_TIMELOCK_SIGNING_JOB ->
        response.renewResultCase == RenewResultCase.RENEW_NODE_ZERO_TIMELOCK_RESULT && response.renewNodeZeroTimelockResult.hasNode()
    SigningJobsCase.DECREMENT_REFUND_TIMELOCK_SIGNING_JOB ->
        response.renewResultCase == RenewResultCase.DECREMENT_REFUND_TIMELOCK_RESULT && response.decrementRefundTimelockResult.hasNode()
    else -> false
}

/**
 * A leaf renewal's idempotency key: the txid of the refund transaction being replaced, as the
 * reference SDK keys all three renewal variants. It changes with every renewal, so it names
 * exactly one.
 */
internal fun renewalIdempotencyKey(node: Spark.TreeNode): String = RawTransaction.parse(node.refundTx.toByteArray(), context = "refund tx").txidHex
