package gy.pig.spark

import com.google.protobuf.ByteString
import com.google.protobuf.Empty
import com.google.protobuf.Timestamp
import kotlinx.coroutines.sync.withLock
import spark.Spark
import uniffi.spark_frost.*
import java.util.UUID

/**
 * Leaves that can be sent right now.
 *
 * Renewable leaves are renewed first (best effort, as the reference SDK's leaf manager does before
 * every spend): those whose refund timelock is in the coordinator's renewable range, and RETURNED
 * leaves from a Lightning send that was returned. Leaves that still cannot move are left out,
 * since including them would only make the whole operation fail: frozen leaves (refund timelock
 * below 100, reported as [SatsBalance.frozen]) and any renewable leaf the operators did not renew. Every spend path ([send], [payLightningInvoice], [withdraw],
 * [withdrawAll], swaps) selects from this set, so it is also the right basis for an app's
 * "send everything" amount.
 */
public suspend fun SparkWallet.getSpendableLeaves(): List<SparkLeaf> {
    var leaves = getLeaves()
    if (renewalCandidates(leaves).renewable.isNotEmpty()) {
        bestEffort { renewExhaustedLeaves() }
        leaves = getLeaves()
    }
    return movableLeaves(leaves)
}

/** Spendable leaves helper for callers already holding [SparkWallet.spendLock]. */
internal suspend fun SparkWallet.getSpendableLeavesLocked(): List<SparkLeaf> {
    var leaves = getLeaves()
    if (renewalCandidates(leaves).renewable.isNotEmpty()) {
        bestEffort { renewExhaustedLeavesLocked() }
        leaves = getLeaves()
    }
    return movableLeaves(leaves)
}

/** Leaves whose rounded refund timelock is above the floor and can therefore be transferred ([isSpendable]). */
internal fun movableLeaves(leaves: List<SparkLeaf>): List<SparkLeaf> = leaves.filter { it.isSpendable }

/**
 * Select leaves that exactly cover the target amount. If no exact match exists, triggers a
 * leaf swap via the SSP to split leaves into the required denominations.
 * Callers must already hold [SparkWallet.spendLock].
 *
 * Critical: this NEVER overspends. Spark transfers spend the entire selected leaf set,
 * so picking more than `amountSats` would silently lose the difference.
 */
internal suspend fun SparkWallet.selectLeavesWithSwap(amountSats: Long): List<SparkLeaf> {
    val leaves = getSpendableLeavesLocked()

    // First try exact selection (leaves that sum exactly to the target)
    tryExactSelection(leaves, amountSats)?.let { return it }

    // No exact match — swap leaves via SSP to get right denominations
    requestLeavesSwapLocked(targetAmounts = listOf(amountSats))

    // Retry selection with the swap's output (must find exact match — never overspend). The SSP
    // may return leaves in the renewal range; renew them rather than leave them out, as the
    // reference SDK does before it uses swap outputs.
    return tryExactSelection(getSpendableLeavesLocked(), amountSats)
        ?: throw SparkError.InvalidResponse("Failed to select leaves for target amount $amountSats after swap")
}

/**
 * Request a leaf swap via SSP: splits existing leaves into target denominations.
 * Returns the wallet's leaves after the swap completes (with new claimed leaves).
 */
internal suspend fun SparkWallet.requestLeavesSwap(targetAmounts: List<Long>): List<SparkLeaf> = spendLock.withLock {
    requestLeavesSwapLocked(targetAmounts)
}

/** Unlocked swap helper for callers already holding [SparkWallet.spendLock]. */
internal suspend fun SparkWallet.requestLeavesSwapLocked(targetAmounts: List<Long>): List<SparkLeaf> {
    val totalTarget = checkedPositiveSum(targetAmounts, label = "swap target amounts")
    val leaves = getSpendableLeavesLocked()

    // Select leaves covering the total target (smallest first)
    val sorted = leaves.sortedBy { it.valueSats }
    val selected = mutableListOf<SparkLeaf>()
    var total = 0L
    for (leaf in sorted) {
        if (total >= totalTarget) break
        selected.add(leaf)
        total = try {
            Math.addExact(total, leaf.valueSats)
        } catch (_: ArithmeticException) {
            throw SparkError.InvalidResponse("Leaf value sum overflowed")
        }
    }
    if (total < totalTarget) throw SparkError.InsufficientBalance(need = totalTarget, have = total)

    return processSwapBatch(leaves = selected, targetAmounts = targetAmounts)
}

/** Overflow-checked sum of a non-empty list of positive satoshi amounts. */
internal fun checkedPositiveSum(values: List<Long>, label: String): Long {
    if (values.isEmpty()) throw SparkError.InvalidArgument("$label must not be empty")
    var sum = 0L
    for (value in values) {
        if (value <= 0) throw SparkError.InvalidArgument("$label must contain only positive amounts, got $value")
        sum = try {
            Math.addExact(sum, value)
        } catch (_: ArithmeticException) {
            throw SparkError.InvalidArgument("$label sum overflows")
        }
    }
    return sum
}

private data class LeafSigningInfo(val leafID: String, val selfCommitment: SigningCommitment, val sighash: ByteArray)

/**
 * Process a batch of leaves through the swap flow:
 * 1. Build refund txs with adaptor signatures and send to coordinator
 * 2. Aggregate FROST signatures with adaptor pubkey
 * 3. Call SSP `request_swap` mutation
 * 4. Claim the counter-swap inbound transfer the SSP creates (`claimTransfer` verifies network and sender leaf signatures)
 */
internal suspend fun SparkWallet.processSwapBatch(leaves: List<SparkLeaf>, targetAmounts: List<Long>,): List<SparkLeaf> {
    val totalAmountSats = checkedPositiveSum(leaves.map { it.valueSats }, label = "swap leaves")
    val totalTarget = checkedPositiveSum(targetAmounts, label = "swap target amounts")
    if (totalTarget > totalAmountSats) {
        throw SparkError.InvalidArgument("swap target total $totalTarget exceeds selected leaf total $totalAmountSats")
    }

    val stub = getCoordinatorStub()
    val networkStr = config.network.networkString
    val receiverPubKey = config.requireSspIdentityPublicKey()

    val soListResponse = stub.getSigningOperatorList(Empty.getDefaultInstance())
    val soOperators = soListResponse.signingOperatorsMap

    val adaptorPrivKey = randomSecretKeyBytes()
    val adaptorPubKey = try {
        getPublicKeyBytes(adaptorPrivKey, true)
    } finally {
        adaptorPrivKey.fill(0)
    }

    val transferID = UUID.randomUUID().toString().lowercase()
    val expiryTime = Timestamp.newBuilder()
        .setSeconds((serverClock.nowMillis() / 1000) + 16 * 24 * 60 * 60)
        .build()

    val leafIDs = leaves.map { it.id }
    val commitmentsRequest = Spark.GetSigningCommitmentsRequest.newBuilder()
        .setCount(1)
        .addAllNodeIds(leafIDs)
        .build()
    val commitmentsResponse = stub.getSigningCommitments(commitmentsRequest)
    val allCommitments = commitmentsResponse.signingCommitmentsList
    if (allCommitments.size < leaves.size) {
        throw SparkError.InvalidResponse("Got ${allCommitments.size} signing commitments, need ${leaves.size}")
    }

    val cpfpRefundJobs = mutableListOf<Spark.UserSignedTxSigningJob>()
    val leafSigningInfos = mutableListOf<LeafSigningInfo>()

    for (i in leaves.indices) {
        val leaf = leaves[i]
        val node = leaf.node ?: throw SparkError.InvalidResponse("Leaf ${leaf.id} missing node data")
        val oldSigningKey = signer.deriveLeafSigningKey(leaf.id)
        try {
            val verifyingKey = node.verifyingPublicKey.toByteArray()
            val cpfpCommitments = allCommitments[i].signingNonceCommitmentsMap
            val (cpfpSequence, _) = computeNextSequences(node.refundTx.toByteArray())

            val cpfpNodeTx = node.nodeTx.toByteArray()
            val cpfpRefund = constructRefundTx(
                tx = cpfpNodeTx,
                vout = 0u,
                pubkey = receiverPubKey,
                network = networkStr,
                sequence = cpfpSequence,
            )

            val publicKey = getPublicKeyBytes(oldSigningKey, true)
            val keyPackage = KeyPackage(secretKey = oldSigningKey, publicKey = publicKey, verifyingKey = verifyingKey)
            val nonceResult = frostNonce(keyPackage)

            val nativeCommitments = cpfpCommitments.mapValues { (_, proto) ->
                SigningCommitment(hiding = proto.hiding.toByteArray(), binding = proto.binding.toByteArray())
            }

            val userSignature = signFrost(
                msg = cpfpRefund.sighash,
                keyPackage = keyPackage,
                nonce = nonceResult.nonce,
                selfCommitment = nonceResult.commitment,
                statechainCommitments = nativeCommitments,
                adaptorPublicKey = adaptorPubKey,
                adaptorV2 = true,
            )

            val signingCommitmentsBuilder = Spark.SigningCommitments.newBuilder()
            for ((soID, commitment) in cpfpCommitments) {
                signingCommitmentsBuilder.putSigningCommitments(soID, commitment)
            }

            val job = Spark.UserSignedTxSigningJob.newBuilder()
                .setLeafId(leaf.id)
                .setSigningPublicKey(ByteString.copyFrom(publicKey))
                .setRawTx(ByteString.copyFrom(cpfpRefund.tx))
                .setSigningNonceCommitment(
                    common.Common.SigningCommitment.newBuilder()
                        .setHiding(ByteString.copyFrom(nonceResult.commitment.hiding))
                        .setBinding(ByteString.copyFrom(nonceResult.commitment.binding))
                        .build()
                )
                .setUserSignature(ByteString.copyFrom(userSignature))
                .setSigningCommitments(signingCommitmentsBuilder.build())
                .build()
            cpfpRefundJobs.add(job)

            leafSigningInfos.add(
                LeafSigningInfo(
                    leafID = leaf.id,
                    selfCommitment = nonceResult.commitment,
                    sighash = cpfpRefund.sighash,
                )
            )
        } finally {
            signer.zeroIfOwned(oldSigningKey)
        }
    }

    val (_, tweakPackage) = KeyTweakHelper.buildSendPackage(
        transferID = transferID,
        leaves = leaves,
        receiverPubKey = receiverPubKey,
        signer = signer,
        soOperators = soOperators,
        signingOperatorConfigs = config.signingOperators,
        threshold = config.signingThreshold,
    )

    val transferPackageBuilder = Spark.TransferPackage.newBuilder()
        .setUserSignature(ByteString.copyFrom(tweakPackage.signature))
        .setHashVariant(Spark.HashVariant.HASH_VARIANT_V2)
        .addAllLeavesToSend(cpfpRefundJobs)
    // direct/directFromCpfp cleared for swaps (matching JS/Swift SDK)
    for ((soID, cipher) in tweakPackage.keyTweakPackage) {
        transferPackageBuilder.putKeyTweakPackage(soID, ByteString.copyFrom(cipher))
    }

    val transferReq = Spark.StartTransferRequest.newBuilder()
        .setTransferId(transferID)
        .setOwnerIdentityPublicKey(ByteString.copyFrom(signer.identityPublicKey))
        .setReceiverIdentityPublicKey(ByteString.copyFrom(receiverPubKey))
        .setExpiryTime(expiryTime)
        .setTransferPackage(transferPackageBuilder.build())
        .build()

    val swapRequest = Spark.InitiateSwapPrimaryTransferRequest.newBuilder()
        .setTransfer(transferReq)
        .setAdaptorPublicKeys(
            Spark.AdaptorPublicKeyPackage.newBuilder()
                .setAdaptorPublicKey(ByteString.copyFrom(adaptorPubKey))
                .setAdaptorV2(true)
                .build()
        )
        .build()

    val swapResponse = stub.initiateSwapPrimaryTransfer(swapRequest)
    if (!swapResponse.hasTransfer()) {
        throw SparkError.InvalidResponse("No transfer in swap response")
    }

    val userLeaves = buildSwapUserLeaves(swapResponse, leafSigningInfos, cpfpRefundJobs, adaptorPubKey)
    val sspResponse = sspClient.executeRaw(
        query = GraphQLMutations.REQUEST_SWAP,
        variables = mapOf(
            "adaptor_pubkey" to adaptorPubKey.toHexString(),
            "total_amount_sats" to totalAmountSats,
            "target_amount_sats" to targetAmounts,
            "fee_sats" to 0L,
            "user_leaves" to userLeaves,
            "user_outbound_transfer_external_id" to swapResponse.transfer.id,
        ),
    )

    val request = sspResponse.optJSONObject("request_swap")?.optJSONObject("request")
        ?: throw SparkError.InvalidResponse("Leaf swap request failed: no request")
    val status = request.stringOrNull("leaves_swap_request_status").orEmpty()
    if (status == "FAILED" || status.isEmpty()) {
        throw SparkError.InvalidResponse("Leaf swap request failed: status=$status")
    }
    val sparkId = request.optJSONObject("leaves_swap_request_inbound_transfer")?.stringOrNull("transfer_spark_id")
    if (sparkId.isNullOrEmpty()) throw SparkError.InvalidResponse("Leaf swap missing spark id")

    // Query the inbound transfer by spark ID and claim it (`claimTransfer` enforces network and
    // sender leaf-signature verification).
    val inboundTransferProto = queryTransferById(sparkId)
    claimTransfer(inboundTransferProto)

    return getLeaves()
}

/**
 * Aggregate FROST adaptor signatures and format `user_leaves` for SSP `request_swap`. Every leaf
 * sent to the coordinator must have a signing result.
 */
private fun buildSwapUserLeaves(
    swapResponse: Spark.InitiateSwapPrimaryTransferResponse,
    leafSigningInfos: List<LeafSigningInfo>,
    cpfpRefundJobs: List<Spark.UserSignedTxSigningJob>,
    adaptorPubKey: ByteArray,
): List<Map<String, String>> {
    val signingResultsByID = swapResponse.signingResultsList.associateBy { it.leafId }
    val jobsByID = cpfpRefundJobs.associateBy { it.leafId }
    val transferLeavesByID = swapResponse.transfer.leavesList.associateBy { it.leaf.id }

    return leafSigningInfos.map { info ->
        val signingResult = signingResultsByID[info.leafID]
            ?: throw SparkError.InvalidResponse("Coordinator omitted signing result for swap leaf ${info.leafID}")
        val job = jobsByID[info.leafID]
            ?: throw SparkError.InvalidResponse("Missing signing job for swap leaf ${info.leafID}")
        val sigResult = signingResult.refundTxSigningResult

        val soCommitments = sigResult.signingNonceCommitmentsMap.mapValues { (_, c) ->
            SigningCommitment(hiding = c.hiding.toByteArray(), binding = c.binding.toByteArray())
        }
        val soSignatures = sigResult.signatureSharesMap.mapValues { it.value.toByteArray() }
        val soPublicKeys = sigResult.publicKeysMap.mapValues { it.value.toByteArray() }

        val aggregated = aggregateFrost(
            msg = info.sighash,
            statechainCommitments = soCommitments,
            selfCommitment = info.selfCommitment,
            statechainSignatures = soSignatures,
            selfSignature = job.userSignature.toByteArray(),
            statechainPublicKeys = soPublicKeys,
            selfPublicKey = job.signingPublicKey.toByteArray(),
            verifyingKey = signingResult.verifyingKey.toByteArray(),
            adaptorPublicKey = adaptorPubKey,
            adaptorV2 = true,
        )
        val adaptorSigHex = aggregated.toHexString()
        val transferLeaf = transferLeavesByID[info.leafID]
        val rawRefundHex = transferLeaf?.intermediateRefundTx?.toByteArray()?.toHexString().orEmpty()
        val directRawRefundHex = transferLeaf?.intermediateDirectRefundTx?.toByteArray()?.toHexString().orEmpty()
        val directFromCpfpRawRefundHex = transferLeaf?.intermediateDirectFromCpfpRefundTx?.toByteArray()?.toHexString().orEmpty()

        mapOf(
            "leaf_id" to info.leafID,
            "raw_unsigned_refund_transaction" to rawRefundHex,
            "direct_raw_unsigned_refund_transaction" to directRawRefundHex,
            "direct_from_cpfp_raw_unsigned_refund_transaction" to directFromCpfpRawRefundHex,
            "adaptor_added_signature" to adaptorSigHex,
            "direct_adaptor_added_signature" to adaptorSigHex,
            "direct_from_cpfp_adaptor_added_signature" to adaptorSigHex,
        )
    }
}

/**
 * A transfer this wallet sent or receives, by id, from the operators' by-id lookup
 * (`query_transfers_by_id`, the reference SDK's `queryTransfer`): the whole transfer, every
 * receiver's leaves included.
 */
internal suspend fun SparkWallet.queryTransferById(transferId: String): Spark.Transfer =
    queryTransferByIdOrNull(transferId) ?: throw SparkError.InvalidResponse("Transfer not found: $transferId")

/** The transfer with [transferId] in which this wallet takes part, or `null` when the coordinator has none. */
internal suspend fun SparkWallet.queryTransferByIdOrNull(transferId: String): Spark.Transfer? {
    val stub = getCoordinatorStub()
    val request = Spark.QueryTransfersByIdRequest.newBuilder()
        .addTransferIds(transferId)
        .setNetwork(config.network.toProto())
        .build()
    val response = stub.queryTransfersById(request)
    // Only the transfer that was asked for (UUIDs compare case-insensitively).
    return response.transfersList.firstOrNull { it.id.equals(transferId, ignoreCase = true) }
}

/**
 * Try to find leaves that exactly sum to the target amount.
 * Greedy descending: only adds a leaf if it fits in the remaining amount.
 * Returns null if no exact combination is found.
 */
internal fun tryExactSelection(leaves: List<SparkLeaf>, amountSats: Long): List<SparkLeaf>? {
    // Single-leaf exact match
    leaves.firstOrNull { it.valueSats == amountSats }?.let { return listOf(it) }

    val sorted = leaves.sortedByDescending { it.valueSats }
    val selected = mutableListOf<SparkLeaf>()
    var remaining = amountSats
    for (leaf in sorted) {
        if (leaf.valueSats <= remaining) {
            selected.add(leaf)
            remaining -= leaf.valueSats
            if (remaining == 0L) return selected
        }
    }
    return null
}
