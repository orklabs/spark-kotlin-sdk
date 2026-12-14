package gy.pig.spark

import com.google.protobuf.ByteString
import com.google.protobuf.Empty
import com.google.protobuf.Timestamp
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import spark.Spark
import spark.SparkServiceGrpcKt
import uniffi.spark_frost.RefundTxTrioResult
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * Send sats to another Spark wallet identified by its bech32m Spark address
 * (`spark1...` on mainnet, `sparkrt1...` on regtest). The address must be for the wallet's
 * network.
 *
 * [transferId], and what a failed send reports, work as in the
 * `send(receiverIdentityPublicKey, amountSats, transferId)` overload.
 *
 * @throws SparkError.InvalidAddress for a malformed address, one for another network, or a
 *   Spark invoice: sending to it as an address would ignore its amount, expiry and sender, and
 *   the payee would not see it paid.
 */
public suspend fun SparkWallet.send(receiverSparkAddress: String, amountSats: Long, transferId: String? = null): SparkTransfer {
    val receiver = SparkAddress.decode(receiverSparkAddress, config.network)
    return send(receiverIdentityPublicKey = receiver, amountSats = amountSats, transferId = transferId)
}

/** Validate the arguments of a Spark transfer before any leaf is selected or swapped. */
internal fun validateSendArguments(receiverIdentityPublicKey: ByteArray, amountSats: Long) {
    if (amountSats <= 0) {
        throw SparkError.InvalidArgument("amountSats must be positive, got $amountSats")
    }
    if (receiverIdentityPublicKey.size != 33 ||
        (receiverIdentityPublicKey[0] != 0x02.toByte() && receiverIdentityPublicKey[0] != 0x03.toByte())
    ) {
        throw SparkError.InvalidArgument("receiverIdentityPublicKey must be a 33-byte compressed secp256k1 public key")
    }
}

/**
 * Send sats to another Spark wallet identified by its 33-byte compressed identity public key.
 * Leaves are selected from [getSpendableLeaves] and swapped to exactly [amountSats] first.
 *
 * A send can commit after its start call failed, so a failed call is looked up on every operator
 * before anything is reported. A send that committed returns its transfer. One whose outcome the
 * operators cannot show yet throws [SparkError.SendOutcomeUnknown]: resolve it with
 * [resolveSendOutcome] before paying again, over Spark or any other rail. One that can never
 * commit throws the send's own error. A send whose coroutine is cancelled may still commit: pass
 * a [transferId] to be able to resolve it.
 *
 * @param transferId The send's id, a UUID other than nil, sent lower-cased; one is chosen when it
 *   is `null`. Retry a send whose outcome is unknown under the same id: the operators commit an id
 *   at most once, and a send already committed under it throws [SparkError.TransferIdInUse] with
 *   that transfer. Move to a new id only once [resolveSendOutcome] reports
 *   [SendOutcome.NotSent]. The wallet remembers unresolved sends in memory only.
 */
public suspend fun SparkWallet.send(receiverIdentityPublicKey: ByteArray, amountSats: Long, transferId: String? = null): SparkTransfer {
    validateSendArguments(receiverIdentityPublicKey, amountSats)
    val callerTransferId = LightningValidator.normalizeTransferId(transferId)
    // A caller's id is never swapped for a new one: the caller may send again under it, and two ids
    // could then both commit.
    val transferID = callerTransferId ?: UUID.randomUUID().toString().lowercase()
    return underWay(transferID) {
        spendLock.withLock {
            val leaves = try {
                selectLeavesWithSwap(amountSats)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw earlierSendStaysOpen(callerTransferId, e)
            }
            val attempt = SparkSendAttempt(
                transferId = transferID,
                idFromCaller = callerTransferId != null,
                retriesRefusedAttempt = false,
                leaves = leaves,
                receiver = receiverIdentityPublicKey,
            )
            sendAttempt(attempt, callerTransferId) { selectLeavesWithSwap(amountSats) }
        }
    }
}

/**
 * Transfer exactly [selectedLeaves] to the receiver in one Spark transfer, under an id the SDK
 * chooses. A failed start call is looked up as [send] does, and a refused one resends the same
 * leaves.
 */
internal suspend fun SparkWallet.transferLeaves(selectedLeaves: List<SparkLeaf>, receiverIdentityPublicKey: ByteArray): SparkTransfer {
    val transferID = UUID.randomUUID().toString().lowercase()
    return underWay(transferID) {
        spendLock.withLock {
            val attempt = SparkSendAttempt(
                transferId = transferID,
                idFromCaller = false,
                retriesRefusedAttempt = false,
                leaves = selectedLeaves,
                receiver = receiverIdentityPublicKey,
            )
            sendAttempt(attempt, callerTransferId = null) { selectedLeaves }
        }
    }
}

/**
 * Runs [body] as the one send under way under [transferId]. The operators already commit an id at
 * most once; one send at a time keeps what the caller is told about the id clear.
 */
private suspend fun <T> SparkWallet.underWay(transferId: String, body: suspend () -> T): T {
    if (!sendAttempts.start(transferId)) {
        throw SparkError.SendOutcomeUnknown(transferId, "an earlier send under this transfer id is still under way")
    }
    try {
        return body()
    } finally {
        sendAttempts.finish(transferId)
    }
}

/**
 * Sends [attempt], and once more under its id if the operators refused it for an unavailable leaf
 * and none holds a row, from the leaves [reselect] gives.
 */
private suspend fun SparkWallet.sendAttempt(attempt: SparkSendAttempt, callerTransferId: String?, reselect: suspend () -> List<SparkLeaf>,): SparkTransfer =
    when (val result = sendResolvingOutcome(attempt)) {
        is SendAttemptResult.Sent -> result.transfer
        is SendAttemptResult.NotStarted -> throw earlierSendStaysOpen(callerTransferId, result.error)
        is SendAttemptResult.Refused -> resendRefused(attempt, result.error, reselect)
    }

/**
 * What became of a send reported with [SparkError.SendOutcomeUnknown]. Unlike [getTransfer], which
 * asks only the coordinator, it can tell a send that unwound from one still in flight, once every
 * participant (every operator but the coordinator) holds a row under its id.
 *
 * [SendOutcome.Unknown] means the operators cannot show either yet. A send that some participant
 * never stored stays unknown, since that participant could still take a copy of the call. Sending
 * the same payment again under the same [transferId] settles it.
 *
 * The stored transfer is checked against what the send carried while this wallet remembers the
 * send, in memory. Otherwise only the sender can be checked, so a reused id reads as whichever
 * request holds it.
 *
 * @throws SparkError.InvalidArgument when [transferId] is not a UUID, or is the nil UUID.
 */
public suspend fun SparkWallet.resolveSendOutcome(transferId: String): SendOutcome {
    val id = LightningValidator.normalizeTransferId(transferId) ?: transferId
    val attempt = sendAttempts.unresolvedAttempt(id) ?: AttemptedSend(transferId = id)
    val identity = signer.identityPublicKey
    return when (val outcome = outcomeOfFailedSend(attempt, FailedSendLookup.STANDARD)) {
        // A refusal alone does not show the send can never commit.
        FailedSendOutcome.Unknown, FailedSendOutcome.Refused -> SendOutcome.Unknown
        is FailedSendOutcome.NotSent -> {
            sendAttempts.settle(id)
            SendOutcome.NotSent
        }
        is FailedSendOutcome.Committed -> {
            sendAttempts.settle(id)
            SendOutcome.Committed(outcome.transfer.toSparkTransfer(identity))
        }
        is FailedSendOutcome.IdInUse -> {
            sendAttempts.settle(id)
            SendOutcome.IdInUse(outcome.transfer.toSparkTransfer(identity))
        }
    }
}

/**
 * Sends one attempt. A start call that fails is looked up before anything is reported: see
 * [send].
 */
private suspend fun SparkWallet.sendResolvingOutcome(attempt: SparkSendAttempt): SendAttemptResult {
    val prepared = try {
        prepareTransfer(attempt)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return SendAttemptResult.NotStarted(e)
    }
    val identity = signer.identityPublicKey
    val failure = when (val started = startTransfer(attempt, prepared)) {
        is StartTransferResult.Started -> {
            sendAttempts.settle(attempt.transferId)
            return SendAttemptResult.Sent(started.transfer.toSparkTransfer(identity))
        }
        is StartTransferResult.Failed -> started.failure
    }

    // A refusal of the request answers only the copy that got it. One sent before it, by this
    // client or by a layer below it that this client cannot see, may have committed. So only a call
    // that never went out is not looked up, and under an id that may carry an earlier attempt, not
    // even that.
    val earlierAttempt = attempt.idFromCaller || attempt.retriesRefusedAttempt
    if (!earlierAttempt && !failure.resent && failure.failedBeforeDispatch) throw failure.error
    // A refusal says something about the send only for a call sent once, under a fresh id the SDK
    // chose. After a resend it answers only the last copy.
    val lookedUp = if (!earlierAttempt && !failure.resent) {
        attempt.attempted.copy(
            refusedForUnavailableLeaf = refusedForUnavailableLeaf(failure.error),
            refusedOnRequest = refusedOnRequest(failure.error),
        )
    } else {
        attempt.attempted
    }
    val outcome = try {
        outcomeOfFailedSend(lookedUp, FailedSendLookup.STANDARD)
    } catch (e: CancellationException) {
        // Cancelled while it is looked up, the send may still commit, as one cancelled during its
        // start call may.
        sendAttempts.recordUnresolved(attempt.attempted)
        throw e
    }
    return failedSendResult(attempt, failure, outcome)
}

/** What a send whose start call failed reports, once the operators were asked about it. */
private fun SparkWallet.failedSendResult(attempt: SparkSendAttempt, failure: StartTransferFailure, outcome: FailedSendOutcome): SendAttemptResult {
    val identity = signer.identityPublicKey
    return when (outcome) {
        is FailedSendOutcome.Committed -> {
            sendAttempts.settle(attempt.transferId)
            SendAttemptResult.Sent(outcome.transfer.toSparkTransfer(identity))
        }
        is FailedSendOutcome.IdInUse -> {
            sendAttempts.settle(attempt.transferId)
            throw SparkError.TransferIdInUse(attempt.transferId, outcome.transfer.toSparkTransfer(identity))
        }
        FailedSendOutcome.Unknown -> {
            // Kept without its refusal: once the caller has the id, another send under it may be
            // on its way, which a later lookup cannot see.
            sendAttempts.recordUnresolved(attempt.attempted)
            throw SparkError.SendOutcomeUnknown(attempt.transferId, failure.error.toString())
        }
        is FailedSendOutcome.NotSent -> {
            sendAttempts.settle(attempt.transferId)
            throw failure.error
        }
        FailedSendOutcome.Refused -> SendAttemptResult.Refused(failure.error)
    }
}

/**
 * The operators refused [refused] for an unavailable leaf, and none holds a row under its id. A
 * late copy of that call, made below the SDK or replayed by an operator that received it, could
 * still commit once the other flow lets go of the leaf. So the send goes out again under the same
 * id, once, from the leaves [reselect] gives: an id commits at most once.
 *
 * A send cancelled before this settles it is kept unresolved, for the late copy. A resend that
 * went out was kept already and stays so: a later lookup checks what it carried, as one does
 * when nothing is cancelled.
 */
private suspend fun SparkWallet.resendRefused(refused: SparkSendAttempt, refusal: Throwable, reselect: suspend () -> List<SparkLeaf>,): SparkTransfer = try {
    sendAgainUnderRefusedId(refused, refusal, reselect)
} catch (e: CancellationException) {
    if (sendAttempts.unresolvedAttempt(refused.transferId) == null) sendAttempts.recordUnresolved(refused.attempted)
    throw e
}

/** What [resendRefused] does, short of keeping a cancelled send. */
private suspend fun SparkWallet.sendAgainUnderRefusedId(
    refused: SparkSendAttempt,
    refusal: Throwable,
    reselect: suspend () -> List<SparkLeaf>,
): SparkTransfer {
    val leaves = try {
        reselect()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return refusedSendLeftOpen(refused, refusal, resendError = e)
    }
    val resend = SparkSendAttempt(
        transferId = refused.transferId,
        idFromCaller = false,
        retriesRefusedAttempt = true,
        leaves = leaves,
        receiver = refused.receiver,
    )
    return when (val result = sendResolvingOutcome(resend)) {
        is SendAttemptResult.Sent -> result.transfer
        is SendAttemptResult.NotStarted -> refusedSendLeftOpen(refused, refusal, resendError = result.error)
        is SendAttemptResult.Refused -> refusedSendLeftOpen(refused, refusal, resendError = result.error)
    }
}

/**
 * A refusal left the send's id with no row on any operator, and no resend under that id went out.
 * A late copy of the refused call could still commit, so the send is unknown, unless the operators
 * now show what became of one: the selection before the resend gave it time.
 */
private suspend fun SparkWallet.refusedSendLeftOpen(refused: SparkSendAttempt, refusal: Throwable, resendError: Throwable): SparkTransfer {
    val attempt = refused.attempted
    when (val outcome = outcomeOfFailedSend(attempt, FailedSendLookup.LATE_COPY)) {
        is FailedSendOutcome.Committed -> {
            sendAttempts.settle(refused.transferId)
            return outcome.transfer.toSparkTransfer(signer.identityPublicKey)
        }
        is FailedSendOutcome.NotSent -> {
            // Every participant holds a row under the id, which refuses any copy.
            sendAttempts.settle(refused.transferId)
            throw refusal
        }
        else -> {
            sendAttempts.recordUnresolved(attempt)
            throw SparkError.SendOutcomeUnknown(
                refused.transferId,
                "$refusal; the resend under the same id could not go out: $resendError",
            )
        }
    }
}

/**
 * A send under a caller's id that fails before going out leaves an earlier send under that id as
 * open as it was. It is reported unknown again, so the caller keeps the id rather than paying
 * under a new one. An id the SDK chose has no earlier send.
 */
internal fun SparkWallet.earlierSendStaysOpen(callerTransferId: String?, error: Throwable): Throwable {
    if (callerTransferId == null || sendAttempts.unresolvedAttempt(callerTransferId) == null) return error
    return SparkError.SendOutcomeUnknown(
        callerTransferId,
        "an earlier send under this transfer id is unresolved, and this one could not go out: $error",
    )
}

/** The status of a failed gRPC call, or `null` for any other failure. */
private fun grpcStatus(error: Throwable): Status? = when (error) {
    is StatusException -> error.status
    is StatusRuntimeException -> error.status
    else -> null
}

/**
 * Whether the operators refused the request itself as malformed. No other copy of the call causes
 * one, though one can arrive after other operators prepared. It answers only the copy that got it,
 * so the send is still looked up.
 *
 * Never add a code that another copy of the call can cause: a duplicate id, a locked leaf, or a
 * rate or concurrency limit (RESOURCE_EXHAUSTED). UNAUTHENTICATED is not one either: it refuses
 * the token, not the request.
 */
internal fun refusedOnRequest(error: Throwable): Boolean = grpcStatus(error)?.code == Status.Code.INVALID_ARGUMENT

/**
 * Whether the coordinator refused the start call because a leaf was unavailable, such as one
 * another device spent. Matched on the message. Other FAILED_PRECONDITION refusals do not count: a
 * feature switch flipped between a call and a copy of it refuses the copy while the call, already
 * past the switch, goes on to commit.
 */
internal fun refusedForUnavailableLeaf(error: Throwable): Boolean {
    val status = grpcStatus(error) ?: return false
    return status.code == Status.Code.FAILED_PRECONDITION && status.description.orEmpty().contains("is not available to transfer")
}

/** What became of a send whose start call failed, read from every operator. It never fails but on cancellation. */
internal suspend fun SparkWallet.outcomeOfFailedSend(attempt: AttemptedSend, lookup: FailedSendLookup): FailedSendOutcome {
    val transferId = attempt.transferId
    return SendOutcomeRules.outcomeOfFailedSend(attempt, signer.identityPublicKey, lookup) {
        lookupSendViews(listOf(transferId), lookup.callTimeout)[transferId]
    }
}

/**
 * What each operator reports for these ids. One call per operator covers every id, and
 * participants are asked only about the ids the coordinator could not settle. A failed or
 * timed-out call reads as unreachable.
 */
internal suspend fun SparkWallet.lookupSendViews(transferIds: List<String>, callTimeout: Duration): Map<String, SendViews> {
    val coordinatorAddress = config.coordinatorAddress
    val participantAddresses = config.signingOperatorAddresses.filter { it != coordinatorAddress }
    val coordinatorViews = queryOperatorViews(coordinatorAddress, transferIds, callTimeout)
    val unsettled = transferIds.filter { coordinatorViews[it] !is OperatorView.Present }
    val participantViews = if (unsettled.isEmpty()) {
        emptyList()
    } else {
        coroutineScope {
            participantAddresses.map { address -> async { queryOperatorViews(address, unsettled, callTimeout) } }.awaitAll()
        }
    }
    return transferIds.associateWith { id ->
        val coordinator = coordinatorViews[id] ?: OperatorView.Unreachable
        if (coordinator is OperatorView.Present) {
            SendViews(coordinator, participants = emptyList())
        } else {
            SendViews(coordinator, participants = participantViews.map { it[id] ?: OperatorView.Unreachable })
        }
    }
}

/**
 * What one operator reports for each id, in one call bounded by [callTimeout], the session
 * token's included.
 */
private suspend fun SparkWallet.queryOperatorViews(address: String, transferIds: List<String>, callTimeout: Duration): Map<String, OperatorView> {
    val request = Spark.QueryTransfersByIdRequest.newBuilder()
        .addAllTransferIds(transferIds)
        .setNetwork(config.network.toProto())
        .build()
    val transfers = withTimeoutOrNull(callTimeout) {
        try {
            val channel = connectionManager.getChannel(address)
            val metadata = getAuthMetadata(address)
            SparkServiceGrpcKt.SparkServiceCoroutineStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                .withDeadlineAfter(callTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                .queryTransfersById(request)
                .transfersList
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    } ?: return transferIds.associateWith { OperatorView.Unreachable }
    val views = transferIds.associateWithTo(mutableMapOf<String, OperatorView>()) { OperatorView.Absent }
    for (transfer in transfers) {
        // Only the ids asked about, and one transfer each: an operator holds one row per id.
        val id = transfer.id.lowercase()
        if (views[id] == OperatorView.Absent) views[id] = OperatorView.Present(transfer)
    }
    return views
}

/**
 * Sends a prepared start call. Everything the request needs is built before this, so a failure
 * here means the call had begun. A cancelled call may still commit, so the attempt is kept as
 * unresolved for a later [resolveSendOutcome].
 */
private suspend fun SparkWallet.startTransfer(attempt: SparkSendAttempt, prepared: PreparedTransfer): StartTransferResult {
    val attempts = CallAttemptLog()
    return try {
        val response = prepared.stub.withOption(CallAttemptLog.CALL_OPTION, attempts).startTransferV2(prepared.request)
        if (response.hasTransfer()) {
            StartTransferResult.Started(response.transfer)
        } else {
            StartTransferResult.Failed(
                StartTransferFailure(
                    error = SparkError.InvalidResponse("the coordinator answered start_transfer_v2 without a transfer"),
                    resent = attempts.resent,
                    failedBeforeDispatch = false,
                ),
            )
        }
    } catch (e: CancellationException) {
        sendAttempts.recordUnresolved(attempt.attempted)
        throw e
    } catch (e: Exception) {
        StartTransferResult.Failed(StartTransferFailure(e, resent = attempts.resent, failedBeforeDispatch = attempts.failedBeforeDispatch))
    }
}

/**
 * Builds an attempt's start call: the operators' nonce commitments, the refund signing jobs and the
 * key tweak package. Nothing has gone out to start the transfer yet.
 */
private suspend fun SparkWallet.prepareTransfer(attempt: SparkSendAttempt): PreparedTransfer {
    val selectedLeaves = attempt.leaves
    val receiverIdentityPublicKey = attempt.receiver
    val stub = getCoordinatorStub()
    val networkStr = config.network.networkString

    val soListResponse = stub.getSigningOperatorList(Empty.getDefaultInstance())
    val soOperators = soListResponse.signingOperatorsMap

    // Get SO signing commitments (count=3: cpfp, direct, directFromCpfp)
    val leafIDs = selectedLeaves.map { it.id }
    val commitmentsRequest = Spark.GetSigningCommitmentsRequest.newBuilder()
        .setCount(3)
        .addAllNodeIds(leafIDs)
        .build()
    val commitmentsResponse = stub.getSigningCommitments(commitmentsRequest)
    val allCommitments = commitmentsResponse.signingCommitmentsList
    if (allCommitments.size < 3 * selectedLeaves.size) {
        throw SparkError.InvalidResponse("Got ${allCommitments.size} signing commitments, need ${3 * selectedLeaves.size}")
    }

    val cpfpRefundJobs = mutableListOf<Spark.UserSignedTxSigningJob>()
    val directRefundJobs = mutableListOf<Spark.UserSignedTxSigningJob>()
    val directFromCpfpRefundJobs = mutableListOf<Spark.UserSignedTxSigningJob>()

    val transferID = attempt.transferId
    val expiryTime = Timestamp.newBuilder()
        .setSeconds((serverClock.nowMillis() / 1000) + 16 * 24 * 60 * 60)
        .build()

    for (i in selectedLeaves.indices) {
        val leaf = selectedLeaves[i]
        val node = leaf.node ?: throw SparkError.InvalidResponse("Leaf ${leaf.id} missing node data")
        val oldSigningKey = signer.deriveLeafSigningKey(leaf.id)
        try {
            val verifyingKey = node.verifyingPublicKey.toByteArray()

            val cpfpCommitments = allCommitments[i].signingNonceCommitmentsMap
            val directCommitments = allCommitments[i + selectedLeaves.size].signingNonceCommitmentsMap
            val directFromCpfpCommitments = allCommitments[i + 2 * selectedLeaves.size].signingNonceCommitmentsMap

            val (cpfpSequence, directSequence) = computeNextSequences(node.refundTx.toByteArray())

            val refundTrio = leafRefundTrio(
                node = node,
                receivingPubkey = receiverIdentityPublicKey,
                network = networkStr,
                sequence = cpfpSequence,
                directSequence = directSequence,
            )

            cpfpRefundJobs.add(
                FrostSigningHelper.buildSigningJob(
                    leafID = leaf.id,
                    signingKey = oldSigningKey,
                    verifyingKey = verifyingKey,
                    rawTx = refundTrio.cpfpRefund.tx,
                    sighash = refundTrio.cpfpRefund.sighash,
                    soCommitments = cpfpCommitments,
                )
            )

            refundTrio.directRefund?.let { directRefund ->
                directRefundJobs.add(
                    FrostSigningHelper.buildSigningJob(
                        leafID = leaf.id,
                        signingKey = oldSigningKey,
                        verifyingKey = verifyingKey,
                        rawTx = directRefund.tx,
                        sighash = directRefund.sighash,
                        soCommitments = directCommitments,
                    )
                )
            }

            directFromCpfpRefundJobs.add(
                FrostSigningHelper.buildSigningJob(
                    leafID = leaf.id,
                    signingKey = oldSigningKey,
                    verifyingKey = verifyingKey,
                    rawTx = refundTrio.directFromCpfpRefund.tx,
                    sighash = refundTrio.directFromCpfpRefund.sighash,
                    soCommitments = directFromCpfpCommitments,
                )
            )
        } finally {
            signer.zeroIfOwned(oldSigningKey)
        }
    }

    val (_, tweakPackage) = KeyTweakHelper.buildSendPackage(
        transferID = transferID,
        leaves = selectedLeaves,
        receiverPubKey = receiverIdentityPublicKey,
        signer = signer,
        soOperators = soOperators,
        signingOperatorConfigs = config.signingOperators,
        threshold = config.signingThreshold,
    )

    val transferPackageBuilder = Spark.TransferPackage.newBuilder()
        .setUserSignature(ByteString.copyFrom(tweakPackage.signature))
        .setHashVariant(Spark.HashVariant.HASH_VARIANT_V2)
        .addAllLeavesToSend(cpfpRefundJobs)
        .addAllDirectLeavesToSend(directRefundJobs)
        .addAllDirectFromCpfpLeavesToSend(directFromCpfpRefundJobs)
    for ((soID, cipher) in tweakPackage.keyTweakPackage) {
        transferPackageBuilder.putKeyTweakPackage(soID, ByteString.copyFrom(cipher))
    }

    val transferRequest = Spark.StartTransferRequest.newBuilder()
        .setTransferId(transferID)
        .setOwnerIdentityPublicKey(ByteString.copyFrom(signer.identityPublicKey))
        .setReceiverIdentityPublicKey(ByteString.copyFrom(receiverIdentityPublicKey))
        .setExpiryTime(expiryTime)
        .setTransferPackage(transferPackageBuilder.build())
        .build()

    return PreparedTransfer(stub, transferRequest)
}

/** One attempt of a Spark send. */
private class SparkSendAttempt(
    val transferId: String,
    /** A caller's id may already carry an earlier attempt of its own. A fresh id the SDK chose cannot. */
    val idFromCaller: Boolean,
    /**
     * Resends under the id of an attempt the operators refused. A late copy of that attempt could
     * still commit, so its transfer is this payment too.
     */
    val retriesRefusedAttempt: Boolean,
    val leaves: List<SparkLeaf>,
    val receiver: ByteArray,
) {
    /**
     * The attempt as a lookup checks it. Either attempt's transfer under a refused id would be this
     * payment, so a resend is matched by its sender alone.
     */
    val attempted: AttemptedSend
        get() = AttemptedSend(
            transferId = transferId,
            leafReceivers = if (retriesRefusedAttempt) null else leaves.associate { it.id to receiver },
        )
}

/** What one attempt of a Spark send came to, short of an error to report. */
private sealed class SendAttemptResult {
    class Sent(val transfer: SparkTransfer) : SendAttemptResult()

    /** It failed before its start call began, and left no transfer anywhere. */
    class NotStarted(val error: Throwable) : SendAttemptResult()

    /**
     * The operators refused it for an unavailable leaf, and none holds a row under its id: see
     * [SendOutcomeRules.refusedLeavingNoRow].
     */
    class Refused(val error: Throwable) : SendAttemptResult()
}

/** A start call, built and ready to go out. */
private class PreparedTransfer(val stub: SparkServiceGrpcKt.SparkServiceCoroutineStub, val request: Spark.StartTransferRequest)

/** What a start call came to. */
private sealed class StartTransferResult {
    class Started(val transfer: Spark.Transfer) : StartTransferResult()

    class Failed(val failure: StartTransferFailure) : StartTransferResult()
}

/**
 * A start call that failed after it began, so it may have left a transfer.
 *
 * @property resent The transport sent the call more than once, and an earlier copy may have reached
 *   a handler: the error answers only the last. See [CallAttemptLog.resent].
 * @property failedBeforeDispatch No copy of the call reached a handler. See
 *   [CallAttemptLog.failedBeforeDispatch].
 */
private class StartTransferFailure(val error: Throwable, val resent: Boolean, val failedBeforeDispatch: Boolean)

/**
 * A leaf's refund transactions paying [receivingPubkey] at the given sequences: the CPFP refund,
 * the direct-from-CPFP refund, and a direct refund when [directNodeTxForRefund] allows one. Each
 * direct refund is charged the fee for the output it spends ([refundTxTrio]).
 */
internal fun leafRefundTrio(node: Spark.TreeNode, receivingPubkey: ByteArray, network: String, sequence: UInt, directSequence: UInt,): RefundTxTrioResult =
    refundTxTrio(
        cpfpNodeTx = node.nodeTx.toByteArray(),
        directNodeTx = directNodeTxForRefund(node),
        receivingPubkey = receivingPubkey,
        network = network,
        sequence = sequence,
        directSequence = directSequence,
    )

/**
 * The direct node transaction a leaf's direct refund spends, or `null` when the leaf has none or
 * is a zero-timelock node. The operators reject a direct refund for a zero node ("zero nodes must
 * not have a direct refund tx"), and zero-timelock renewal leaves exactly that shape: a
 * timelock-0 node transaction together with a direct one. Mirrors the reference SDK's
 * `isZeroNode` check in its refund builders. (Lightning HTLC refunds follow a different rule:
 * the operators expect a direct HTLC refund whenever a direct node transaction exists.)
 */
internal fun directNodeTxForRefund(node: Spark.TreeNode): ByteArray? {
    if (node.directTx.isEmpty || isZeroTimelockNode(node.nodeTx.toByteArray())) return null
    return node.directTx.toByteArray()
}

/**
 * A refund timelock rounded down to the 100-block interval. The operators validate every
 * successor refund against the rounded value (`RoundDownToTimelockInterval`), so a leaf whose
 * timelock is not a multiple of 100 — 740, left by older SDKs — counts as 700.
 */
internal fun roundedTimelock(timelock: UInt): UInt = timelock - timelock % SPARK_TIME_LOCK_INTERVAL.toUInt()

/**
 * Whether a leaf with this refund timelock can be transferred, swapped or exited without a
 * renewal first. The operators require the rounded timelock to stay above 100 so the next refund
 * does not reach zero (`ValidateRenewalTimelockFloor`): a refund timelock of at least 200. Leaves
 * at 100…199 need renewing; below 100 they cannot be renewed either.
 */
internal fun isTransferableRefundTimelock(timelock: UInt): Boolean = roundedTimelock(timelock) > SPARK_TIME_LOCK_INTERVAL.toUInt()

/**
 * The next CPFP and direct refund sequences for a transfer, swap or cooperative exit: the current
 * refund timelock rounded down to the interval, minus 100, and the direct refunds 50 above that —
 * exactly what the operators expect (`ValidateSequence`), and what the reference SDK builds
 * (`createDecrementedTimelockRefundTxs` with `enforceTimelocks`). A raw decrement produced 640
 * for a leaf at 740 where the operators require 600. Bit 30 is kept. Lightning HTLC refunds use
 * [htlcSequences] instead: they are not rounded.
 */
internal fun computeNextSequences(refundTxData: ByteArray): Pair<UInt, UInt> {
    val rawSequence = parseSequenceFromRawTx(refundTxData)
    val currentTimelock = rawSequence and 0xFFFFu
    val bit30 = rawSequence and (1u shl 30)
    // Checked before subtracting: UInt subtraction would silently wrap to a garbage sequence.
    if (!isTransferableRefundTimelock(currentTimelock)) {
        throw SparkError.LeafTimelockExhausted(
            "Leaf timelock exhausted ($currentTimelock, rounded ${roundedTimelock(currentTimelock)} <= " +
                "$SPARK_TIME_LOCK_INTERVAL); needs renewal before it can move",
        )
    }
    val nextTimelock = roundedTimelock(currentTimelock) - SPARK_TIME_LOCK_INTERVAL.toUInt()
    return (bit30 or nextTimelock) to (bit30 or (nextTimelock + SPARK_DIRECT_TIMELOCK_OFFSET.toUInt()))
}

/**
 * Whether the leaf can be transferred, swapped or exited without an operator renewal
 * ([isTransferableRefundTimelock] on its refund transaction).
 */
internal fun timelockCanDecrement(refundTxData: ByteArray): Boolean {
    // An unparseable refund tx is treated as exhausted: the leaf is skipped rather than
    // crashing the caller or being handed to the coordinator with a bogus sequence.
    val sequence = try {
        parseSequenceFromRawTx(refundTxData)
    } catch (_: SparkError) {
        return false
    }
    return isTransferableRefundTimelock(sequence and 0xFFFFu)
}

/**
 * nSequence of the first input of a raw Bitcoin transaction (where Spark keeps leaf timelocks).
 *
 * @throws SparkError.MalformedTransaction when the bytes are not a well-formed transaction.
 */
internal fun parseSequenceFromRawTx(rawTx: ByteArray): UInt = RawTransaction.parse(rawTx, context = "leaf tx").firstInputSequence
