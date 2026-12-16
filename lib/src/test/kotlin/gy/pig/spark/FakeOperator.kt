package gy.pig.spark

import com.google.protobuf.ByteString
import io.grpc.ForwardingServerCall
import io.grpc.InsecureServerCredentials
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.okhttp.OkHttpServerBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import spark.Spark
import spark.SparkServiceGrpcKt
import spark_authn.SparkAuthn
import spark_authn.SparkAuthnServiceGrpcKt
import spark_token.BroadcastTransactionRequest
import spark_token.BroadcastTransactionResponse
import spark_token.CommitStatus
import spark_token.FinalTokenOutput
import spark_token.FinalTokenTransaction
import spark_token.OutputWithPreviousTransactionData
import spark_token.PartialTokenTransaction
import spark_token.QueryTokenMetadataRequest
import spark_token.QueryTokenMetadataResponse
import spark_token.QueryTokenOutputsRequest
import spark_token.QueryTokenOutputsResponse
import spark_token.SparkTokenServiceGrpcKt
import spark_token.TokenMetadata
import spark_token.TokenTransferInput
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * A signing-operator stand-in on a local HTTP/2 port, for exercising the SDK's real transport
 * stack (connection manager, interceptors, authenticator) without mainnet. Kotlin port of the
 * Swift SDK's `FakeOperator.swift`.
 *
 * It issues session tokens through the real authn RPCs (`session-1`, `session-2`, …) and answers
 * SparkService and SparkTokenService calls. Tokens the [rejects] predicate names are refused with
 * UNAUTHENTICATED the way an operator does: before any response headers (its auth interceptor),
 * or after them when an earlier operator interceptor already set a header such as `x-trace-id`.
 * Every successful answer carries the `date` and `x-processing-time-ms` headers the operators'
 * `TimestampHeaderInterceptor` adds. All state is guarded by the instance's monitor.
 */
internal class FakeOperatorState(
    val rejection: Rejection = Rejection.BEFORE_HEADERS,
    /** What `generate_deposit_address` and `generate_static_deposit_address` hand out. */
    val depositAddress: Spark.Address = Spark.Address.getDefaultInstance(),
    private val rejects: (token: String) -> Boolean,
) {
    enum class Rejection { BEFORE_HEADERS, AFTER_HEADERS }

    /** How the event subscription behaves after its `connected` event. */
    sealed interface Subscription {
        /** The stream ends. */
        data object End : Subscription

        /** One heartbeat, then 3 s of silence. */
        data object HeartbeatThenSilence : Subscription

        /** 3 s of silence, without heartbeats. */
        data object Silence : Subscription

        /** These messages, then the stream ends. */
        class Messages(val messages: List<Spark.SubscribeToEventsResponse>) : Subscription
    }

    /** What `broadcast_transaction` does with a V3 transaction. */
    sealed class Broadcast {
        /** Refuses it. */
        object Refuse : Broadcast()

        /**
         * Finalizes it as the operators do ([FakeOperator.finalize]), then alters the answer as a
         * dishonest coordinator would.
         */
        class Finalize(val tamper: (FinalTokenTransaction.Builder) -> Unit = {}) : Broadcast()
    }

    class BroadcastRequest(val request: BroadcastTransactionRequest, val idempotencyKey: String?)

    class Renewal(val request: Spark.RenewLeafRequest, val idempotencyKey: String?)

    var subscription: Subscription = Subscription.End
        @Synchronized get

        @Synchronized set

    /** How far the operator's clock is from the device's, in milliseconds; its answers carry its `date`. */
    var clockOffsetMillis: Long = 0
        @Synchronized get

        @Synchronized set

    /** How long `verify_challenge` takes, in milliseconds. */
    var verifyDelayMillis: Long = 0
        @Synchronized get

        @Synchronized set

    /** Whether `query_token_metadata` fails. */
    var failsTokenMetadata: Boolean = false
        @Synchronized get

        @Synchronized set

    var broadcast: Broadcast = Broadcast.Refuse
        @Synchronized get

        @Synchronized set

    /** What every `initiate_preimage_swap_v3` fails with, unless [preimageSwapAnswer] is set. */
    var preimageSwapError: Status = Status.INTERNAL.withDescription("preimage swap failed")
        @Synchronized get

        @Synchronized set

    /** The transfer every `initiate_preimage_swap_v3` answers with, when set. */
    var preimageSwapAnswer: Spark.Transfer? = null
        @Synchronized get

        @Synchronized set

    /** The wallet setting the coordinator keeps. */
    val walletSetting: FakeWalletSetting = FakeWalletSetting()

    /** What every `query_htlc` fails with, when set. */
    var htlcQueryError: Status? = null
        @Synchronized get

        @Synchronized set

    private val watchtowerRecoveriesList = mutableListOf<Spark.RecoverWatchtowerExitedLeafRequest>()

    /** Every `recover_watchtower_exited_leaf` request, in order. */
    val watchtowerRecoveries: List<Spark.RecoverWatchtowerExitedLeafRequest> @Synchronized get() = watchtowerRecoveriesList.toList()

    /** What `recover_watchtower_exited_leaf` answers; `null` refuses with [FakeOperator.RECOVERY_REFUSAL]. */
    var watchtowerRecoveryAnswer: Spark.RecoverWatchtowerExitedLeafResponse? = null
        @Synchronized get

        @Synchronized set

    @Synchronized
    fun recordWatchtowerRecovery(request: Spark.RecoverWatchtowerExitedLeafRequest) {
        watchtowerRecoveriesList.add(request)
    }

    /** What `start_transfer_v2` does with a call. */
    sealed class StartTransfer {
        /** Commits the transfer, so `query_transfers_by_id` knows it, and answers with it. */
        data object Commit : StartTransfer()

        /** Commits the transfer, then fails with [status]: the answer is lost. */
        class CommitThenFail(val status: Status) : StartTransfer()

        /** Fails with [status], committing nothing. */
        class Fail(val status: Status) : StartTransfer()

        /**
         * Refuses the call's token before any headers, and fails the `verify_challenge` calls
         * after it with [thenVerificationsFail], so no new session can be had.
         */
        class RefuseToken(val thenVerificationsFail: List<Status>) : StartTransfer()
    }

    /** One `query_transfers_by_id` call: the ids asked about, and the time its deadline left. */
    class TransferQuery(val ids: List<String>, val deadlineMillis: Long?)

    private var startTransferScript = listOf<StartTransfer>(StartTransfer.Commit)
    private val startTransferRequestsList = mutableListOf<Spark.StartTransferRequest>()
    private val transferQueriesList = mutableListOf<TransferQuery>()

    /** How long `query_transfers_by_id` takes to answer. */
    var transferQueryDelayMillis: Long = 0
        @Synchronized get

        @Synchronized set

    /** The operators `get_signing_operator_list` names, in index order. */
    var signingOperatorIds: List<String> = listOf(FakeOperator.OPERATOR_IDENTIFIER)
        @Synchronized get

        @Synchronized set

    /** Every `start_transfer_v2` request, in order. */
    val startTransferRequests: List<Spark.StartTransferRequest> @Synchronized get() = startTransferRequestsList.toList()

    /** Every `query_transfers_by_id` call, in order. */
    val transferQueries: List<TransferQuery> @Synchronized get() = transferQueriesList.toList()

    /** What `start_transfer_v2` does with each call, in order; the last one repeats. */
    @Synchronized
    fun setStartTransfer(script: List<StartTransfer>) {
        startTransferScript = script
    }

    /** Records a `start_transfer_v2` request and returns what to do with it. */
    @Synchronized
    fun nextStartTransfer(request: Spark.StartTransferRequest): StartTransfer {
        startTransferRequestsList.add(request)
        val next = startTransferScript.first()
        if (startTransferScript.size > 1) startTransferScript = startTransferScript.drop(1)
        return next
    }

    @Synchronized
    fun recordTransferQuery(query: TransferQuery) {
        transferQueriesList.add(query)
    }

    private val issuedTokensList = mutableListOf<String>()
    private var challenges = 0
    private val verifyFailures = ArrayDeque<Status>()
    private val callsList = mutableListOf<String>()
    private val heldSendsList = mutableListOf<Spark.PreimageRequestWithTransfer>()
    private var pendingTransfersList = listOf<Spark.Transfer>()
    private val knownTransfersList = mutableListOf<Spark.Transfer>()
    private val transferFiltersList = mutableListOf<Spark.TransferFilter>()
    private var tokenOutputsList = listOf<OutputWithPreviousTransactionData>()
    private val metadataRequestSizesList = mutableListOf<Int>()
    private val startedSpendsList = mutableListOf<List<String>>()
    private val broadcastsList = mutableListOf<BroadcastRequest>()
    private var nodesList = listOf<Spark.TreeNode>()
    private val nodePagesList = mutableListOf<List<Long>>()
    private val nodeQueriesList = mutableListOf<Spark.QueryNodesRequest>()
    private val commitmentRequestsList = mutableListOf<Spark.GetSigningCommitmentsRequest>()
    private val renewalsList = mutableListOf<Renewal>()
    private val preimageSwapIdempotencyKeysList = mutableListOf<String>()
    private val swapPrimaryTransferRequestsList = mutableListOf<Spark.InitiateSwapPrimaryTransferRequest>()
    private val cooperativeExitsList = mutableListOf<Spark.CooperativeExitRequest>()

    /** Session tokens handed out by `verify_challenge`, in order. */
    val issuedTokens: List<String> @Synchronized get() = issuedTokensList.toList()

    /** Challenges handed out by `get_challenge`. */
    val challengesIssued: Int @Synchronized get() = challenges

    /** `"<method> <authorization header>"` for every SparkService and SparkTokenService call received. */
    val calls: List<String> @Synchronized get() = callsList.toList()

    /** The methods called, in order. */
    val methods: List<String> get() = calls.map { it.substringBefore(' ') }

    /** The filter of every `query_all_transfers` call, in order. */
    val transferFilters: List<Spark.TransferFilter> @Synchronized get() = transferFiltersList.toList()

    /** Token identifiers per `query_token_metadata` call; more than 500 are refused, as the operators refuse them. */
    val metadataRequestSizes: List<Int> @Synchronized get() = metadataRequestSizesList.toList()

    /** The outputs (`<prev hash hex>:<vout>`) each `broadcast_transaction` spends, in order. */
    val startedSpends: List<List<String>> @Synchronized get() = startedSpendsList.toList()

    /** Each `broadcast_transaction` request and its `x-idempotency-key`, in order. */
    val broadcasts: List<BroadcastRequest> @Synchronized get() = broadcastsList.toList()

    /** What `query_pending_transfers` returns, in one page. */
    val pendingTransfers: List<Spark.Transfer> @Synchronized get() = pendingTransfersList

    /** `[limit, offset]` of every `query_nodes` call. */
    val nodePages: List<List<Long>> @Synchronized get() = nodePagesList.toList()

    /** Every `query_nodes` request, in order. */
    val nodeQueries: List<Spark.QueryNodesRequest> @Synchronized get() = nodeQueriesList.toList()

    /** Every `get_signing_commitments` request, in order. */
    val commitmentRequests: List<Spark.GetSigningCommitmentsRequest> @Synchronized get() = commitmentRequestsList.toList()

    /** Every `renew_leaf` request and its `x-idempotency-key`, in order. */
    val renewals: List<Renewal> @Synchronized get() = renewalsList.toList()

    /** The `x-idempotency-key` of every `initiate_preimage_swap_v3`, in order. */
    val preimageSwapIdempotencyKeys: List<String> @Synchronized get() = preimageSwapIdempotencyKeysList.toList()

    /** Every `initiate_swap_primary_transfer` request, in order. */
    val swapPrimaryTransferRequests: List<Spark.InitiateSwapPrimaryTransferRequest>
        @Synchronized get() = swapPrimaryTransferRequestsList.toList()

    /** Every `cooperative_exit_v2` request, in order. */
    val cooperativeExits: List<Spark.CooperativeExitRequest> @Synchronized get() = cooperativeExitsList.toList()

    @Synchronized
    fun recordSwapPrimaryTransfer(request: Spark.InitiateSwapPrimaryTransferRequest) {
        swapPrimaryTransferRequestsList.add(request)
    }

    @Synchronized
    fun failNextVerifications(errors: List<Status>) {
        verifyFailures.clear()
        verifyFailures.addAll(errors)
    }

    @Synchronized
    fun issueChallenge() {
        challenges++
    }

    /** The error the current `verify_challenge` fails with, if any. */
    @Synchronized
    fun nextVerifyFailure(): Status? = verifyFailures.removeFirstOrNull()

    @Synchronized
    fun issueToken(): String {
        val token = "session-${issuedTokensList.size + 1}"
        issuedTokensList.add(token)
        return token
    }

    /** The operator's current time, as its date header and token expiries state it. */
    val nowMillis: Long get() = System.currentTimeMillis() + clockOffsetMillis

    /** The headers the operators' `TimestampHeaderInterceptor` adds to every successful answer. */
    fun timeHeaders(): Metadata = Metadata().apply {
        put(ServerClock.DATE_KEY, ServerClock.formatDate(Date(nowMillis)))
        put(ServerClock.PROCESSING_TIME_KEY, "1")
    }

    @Synchronized
    fun setNodes(nodes: List<Spark.TreeNode>) {
        nodesList = nodes.sortedBy { it.id }
    }

    @Synchronized
    fun setPendingTransfers(transfers: List<Spark.Transfer>) {
        pendingTransfersList = transfers
    }

    /**
     * Claims a pending transfer as far as the wallet can see it: the transfer leaves the pending
     * set, and its leaves turn AVAILABLE with the refunds the request signed. Null for a transfer
     * that is not pending.
     */
    @Synchronized
    fun claim(request: Spark.ClaimTransferRequest): Spark.Transfer? {
        val transfer = pendingTransfersList.firstOrNull { it.id == request.transferId } ?: return null
        pendingTransfersList = pendingTransfersList.filterNot { it.id == transfer.id }
        val refunds = request.claimPackage.leavesToClaimList.associate { it.leafId to it.rawTx }
        setNodes(
            nodesList + transfer.leavesList.map { claimed ->
                claimed.leaf.toBuilder().setStatus("AVAILABLE").setRefundTx(refunds.getValue(claimed.leaf.id)).build()
            },
        )
        return transfer.toBuilder().setStatus(Spark.TransferStatus.TRANSFER_STATUS_COMPLETED).build()
    }

    /** Records a `cooperative_exit_v2` request and takes the leaves it hands over. */
    @Synchronized
    fun exit(request: Spark.CooperativeExitRequest): Spark.Transfer {
        cooperativeExitsList.add(request)
        val exited = request.transfer.transferPackage.leavesToSendList.map { it.leafId }.toSet()
        nodesList = nodesList.filterNot { it.id in exited }
        return committedTransfer(request.transfer)
    }

    /** Runs on each `query_nodes` request, before it is answered. */
    var onNodeQuery: () -> Unit = {}
        @Synchronized get

        @Synchronized set

    @Synchronized
    fun recordNodeQuery(query: Spark.QueryNodesRequest) {
        nodeQueriesList.add(query)
        onNodeQuery()
    }

    @Synchronized
    fun recordCommitmentRequest(request: Spark.GetSigningCommitmentsRequest) {
        commitmentRequestsList.add(request)
    }

    /**
     * Applies a renewal as far as the wallet can see it: the leaf turns AVAILABLE with the
     * transactions the request signed. Answers the refund decrement and the refund renewal, the
     * arms a RETURNED leaf takes; null for any other arm or an unknown leaf.
     */
    @Synchronized
    fun renew(request: Spark.RenewLeafRequest, idempotencyKey: String?): Spark.RenewLeafResponse? {
        renewalsList.add(Renewal(request, idempotencyKey))
        val index = nodesList.indexOfFirst { it.id == request.leafId }
        if (index < 0) return null
        val renewed = nodesList[index].toBuilder().setStatus("AVAILABLE")
        val response = Spark.RenewLeafResponse.newBuilder()
        when (request.signingJobsCase) {
            Spark.RenewLeafRequest.SigningJobsCase.DECREMENT_REFUND_TIMELOCK_SIGNING_JOB -> {
                val job = request.decrementRefundTimelockSigningJob
                renewed.setRefundTx(job.refundTxSigningJob.rawTx)
                    .setDirectRefundTx(job.directRefundTxSigningJob.rawTx)
                    .setDirectFromCpfpRefundTx(job.directFromCpfpRefundTxSigningJob.rawTx)
                response.setDecrementRefundTimelockResult(Spark.DecrementRefundTimelockResult.newBuilder().setNode(renewed.build()))
            }
            Spark.RenewLeafRequest.SigningJobsCase.RENEW_REFUND_TIMELOCK_SIGNING_JOB -> {
                val job = request.renewRefundTimelockSigningJob
                renewed.setNodeTx(job.nodeTxSigningJob.rawTx)
                    .setDirectTx(job.directNodeTxSigningJob.rawTx)
                    .setRefundTx(job.refundTxSigningJob.rawTx)
                    .setDirectRefundTx(job.directRefundTxSigningJob.rawTx)
                    .setDirectFromCpfpRefundTx(job.directFromCpfpRefundTxSigningJob.rawTx)
                response.setRenewRefundTimelockResult(Spark.RenewRefundTimelockResult.newBuilder().setNode(renewed.build()))
            }
            else -> return null
        }
        nodesList = nodesList.toMutableList().also { it[index] = renewed.build() }
        return response.build()
    }

    /** The page the operators return: every node without a limit, else at most 100 from `offset`. */
    @Synchronized
    fun nodesPage(limit: Long, offset: Long): Map<String, Spark.TreeNode> {
        nodePagesList.add(listOf(limit, offset))
        val start = minOf(offset.toInt(), nodesList.size)
        val end = if (limit > 0) minOf(start + minOf(limit, 100L).toInt(), nodesList.size) else nodesList.size
        return nodesList.subList(start, end).associateBy { it.id }
    }

    @Synchronized
    fun setTokenOutputs(outputs: List<OutputWithPreviousTransactionData>) {
        tokenOutputsList = outputs
    }

    val tokenOutputs: List<OutputWithPreviousTransactionData> @Synchronized get() = tokenOutputsList

    @Synchronized
    fun recordMetadataRequest(size: Int) {
        metadataRequestSizesList.add(size)
    }

    @Synchronized
    fun recordBroadcast(request: BroadcastTransactionRequest, idempotencyKey: String?) {
        startedSpendsList.add(spends(request.partialTokenTransaction.transferInput))
        broadcastsList.add(BroadcastRequest(request, idempotencyKey))
    }

    private fun spends(input: TokenTransferInput): List<String> =
        input.outputsToSpendList.map { "${it.prevTokenTransactionHash.toByteArray().toHexString()}:${it.prevTokenTransactionVout}" }

    @Synchronized
    fun know(transfer: Spark.Transfer) {
        knownTransfersList.add(transfer)
    }

    val knownTransfers: List<Spark.Transfer> @Synchronized get() = knownTransfersList.toList()

    @Synchronized
    fun recordTransferFilter(filter: Spark.TransferFilter) {
        transferFiltersList.add(filter)
    }

    @Synchronized
    fun hold(send: Spark.PreimageRequestWithTransfer) {
        heldSendsList.add(send)
    }

    val heldSends: List<Spark.PreimageRequestWithTransfer> @Synchronized get() = heldSendsList.toList()

    @Synchronized
    fun recordPreimageSwap(idempotencyKey: String) {
        preimageSwapIdempotencyKeysList.add(idempotencyKey)
    }

    /** Records the call; returns whether its token is accepted. */
    @Synchronized
    fun admit(method: String, authorization: String): Boolean {
        callsList.add("$method $authorization")
        val token = authorization.removePrefix("Bearer ")
        return token.isNotEmpty() && !rejects(token)
    }
}

internal object FakeOperator {
    val UNAUTHENTICATED: Status = Status.UNAUTHENTICATED.withDescription("failed to verify token: token has expired")
    val START_REFUSAL: Status = Status.FAILED_PRECONDITION.withDescription("the fake operator starts nothing")

    /** The identifier `broadcast_transaction` reports for a created token. */
    val CREATED_TOKEN_IDENTIFIER: ByteArray = bytes(0x07, 32)

    val IDEMPOTENCY_KEY: Metadata.Key<String> = Metadata.Key.of("x-idempotency-key", Metadata.ASCII_STRING_MARSHALLER)
    private val TRACE_ID_KEY: Metadata.Key<String> = Metadata.Key.of("x-trace-id", Metadata.ASCII_STRING_MARSHALLER)

    /**
     * What the operators answer a V3 transaction with: the partial transaction, with a revocation
     * commitment per output and, for a create, the creation entity key.
     */
    fun finalize(partial: PartialTokenTransaction): FinalTokenTransaction {
        val final = FinalTokenTransaction.newBuilder()
            .setVersion(partial.version)
            .setTokenTransactionMetadata(partial.tokenTransactionMetadata)
        when (partial.tokenInputsCase) {
            PartialTokenTransaction.TokenInputsCase.MINT_INPUT -> final.setMintInput(partial.mintInput)
            PartialTokenTransaction.TokenInputsCase.TRANSFER_INPUT -> final.setTransferInput(partial.transferInput)
            PartialTokenTransaction.TokenInputsCase.CREATE_INPUT -> final.setCreateInput(
                partial.createInput.toBuilder().setCreationEntityPublicKey((byteArrayOf(0x02) + bytes(0x0E, 32)).toByteString()),
            )
            else -> Unit
        }
        partial.partialTokenOutputsList.forEachIndexed { index, output ->
            final.addFinalTokenOutputs(
                FinalTokenOutput.newBuilder()
                    .setPartialTokenOutput(output)
                    .setRevocationCommitment((byteArrayOf(0x03) + bytes(index, 32)).toByteString()),
            )
        }
        return final.build()
    }

    /** Admission and time headers, in front of every service but the token issuer. */
    private class Gate(private val state: FakeOperatorState) : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
            val authorization = headers.get(SparkAuthenticator.AUTHORIZATION_KEY).orEmpty()
            if (!state.admit(call.methodDescriptor.bareMethodName.orEmpty(), authorization)) {
                if (state.rejection == FakeOperatorState.Rejection.AFTER_HEADERS) {
                    call.sendHeaders(Metadata().apply { put(TRACE_ID_KEY, "0af7651916cd43dd8448eb211c80319c") })
                }
                call.close(UNAUTHENTICATED, Metadata())
                return object : ServerCall.Listener<ReqT>() {}
            }
            return next.startCall(TimeHeaders(call, state), headers)
        }
    }

    private class TimeHeaders<ReqT, RespT>(call: ServerCall<ReqT, RespT>, private val state: FakeOperatorState) :
        ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
        override fun sendHeaders(headers: Metadata) {
            headers.merge(state.timeHeaders())
            super.sendHeaders(headers)
        }
    }

    /** Captures the call's `x-idempotency-key` for the handler, which grpc-kotlin does not expose. */
    private class IdempotencyKeys : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
            val context = io.grpc.Context.current().withValue(IDEMPOTENCY_CONTEXT, headers.get(IDEMPOTENCY_KEY))
            return io.grpc.Contexts.interceptCall(context, call, headers, next)
        }
    }

    val IDEMPOTENCY_CONTEXT: io.grpc.Context.Key<String?> = io.grpc.Context.key("x-idempotency-key")

    fun currentIdempotencyKey(): String? = IDEMPOTENCY_CONTEXT.get()

    /** The token-issuing service: every challenge verifies, and each session token is new. */
    private class Authn(private val state: FakeOperatorState) : SparkAuthnServiceGrpcKt.SparkAuthnServiceCoroutineImplBase() {
        override suspend fun getChallenge(request: SparkAuthn.GetChallengeRequest): SparkAuthn.GetChallengeResponse {
            state.issueChallenge()
            return SparkAuthn.GetChallengeResponse.newBuilder()
                .setProtectedChallenge(
                    SparkAuthn.ProtectedChallenge.newBuilder().setChallenge(
                        SparkAuthn.Challenge.newBuilder()
                            .setNonce(bytes(7, 32).toByteString())
                            .setTimestamp(state.nowMillis / 1000),
                    ),
                )
                .build()
        }

        override suspend fun verifyChallenge(request: SparkAuthn.VerifyChallengeRequest): SparkAuthn.VerifyChallengeResponse {
            delay(state.verifyDelayMillis)
            state.nextVerifyFailure()?.let { throw StatusException(it) }
            return SparkAuthn.VerifyChallengeResponse.newBuilder()
                .setSessionToken(state.issueToken())
                .setExpirationTimestamp(state.nowMillis / 1000 + 3_600)
                .build()
        }
    }

    private class SparkService(private val state: FakeOperatorState) : SparkServiceGrpcKt.SparkServiceCoroutineImplBase() {
        override suspend fun queryNodes(request: Spark.QueryNodesRequest): Spark.QueryNodesResponse {
            state.recordNodeQuery(request)
            return Spark.QueryNodesResponse.newBuilder()
                .putAllNodes(state.nodesPage(limit = request.limit, offset = request.offset))
                .setOffset(-1)
                .build()
        }

        /** Answered with valid nonce commitments for the one operator, one set per requested job. */
        override suspend fun getSigningCommitments(request: Spark.GetSigningCommitmentsRequest): Spark.GetSigningCommitmentsResponse {
            state.recordCommitmentRequest(request)
            // `count` is per leaf, and a claim gives the number of leaves instead of their ids.
            val leaves = maxOf(request.nodeIdsCount, request.nodeIdCount)
            return Spark.GetSigningCommitmentsResponse.newBuilder()
                .addAllSigningCommitments(List(request.count * leaves) { operatorCommitments() })
                .build()
        }

        /** Applied by [FakeOperatorState.renew]; any renewal it does not apply is unimplemented. */
        override suspend fun renewLeaf(request: Spark.RenewLeafRequest): Spark.RenewLeafResponse = state.renew(request, currentIdempotencyKey())
            ?: throw StatusException(Status.UNIMPLEMENTED.withDescription("the fake operator does not renew that"))

        override suspend fun generateDepositAddress(request: Spark.GenerateDepositAddressRequest): Spark.GenerateDepositAddressResponse =
            Spark.GenerateDepositAddressResponse.newBuilder().setDepositAddress(state.depositAddress).build()

        override suspend fun generateStaticDepositAddress(request: Spark.GenerateStaticDepositAddressRequest,): Spark.GenerateStaticDepositAddressResponse =
            Spark.GenerateStaticDepositAddressResponse.newBuilder().setDepositAddress(state.depositAddress).build()

        /**
         * Answers as the operators do: up to `limit` held sends that match the transfer ids and
         * payment hashes the query names, if any, and the queried sender for the sender role.
         */
        override suspend fun queryHtlc(request: Spark.QueryHtlcRequest): Spark.QueryHtlcResponse {
            state.htlcQueryError?.let { throw StatusException(it) }
            val matching = state.heldSends.filter { held ->
                (request.transferIdsList.isEmpty() || held.transfer.id in request.transferIdsList) &&
                    (request.paymentHashesList.isEmpty() || held.paymentHash in request.paymentHashesList) &&
                    (request.matchRole != Spark.PreimageRequestRole.PREIMAGE_REQUEST_ROLE_SENDER || held.senderIdentityPubkey == request.identityPublicKey)
            }
            return Spark.QueryHtlcResponse.newBuilder()
                .addAllPreimageRequests(matching.take(minOf(request.limit, 100L).toInt()))
                .setOffset(-1)
                .build()
        }

        override suspend fun queryAllTransfers(request: Spark.TransferFilter): Spark.QueryTransfersResponse {
            state.recordTransferFilter(request)
            return Spark.QueryTransfersResponse.newBuilder().setOffset(-1).build()
        }

        override suspend fun queryPendingTransfers(request: Spark.TransferFilter): Spark.QueryTransfersResponse = Spark.QueryTransfersResponse.newBuilder()
            .addAllTransfers(if (request.offset == 0L) state.pendingTransfers else emptyList())
            .build()

        override suspend fun queryTransfersById(request: Spark.QueryTransfersByIdRequest): Spark.QueryTransfersResponse {
            val deadline = io.grpc.Context.current().deadline
            state.recordTransferQuery(FakeOperatorState.TransferQuery(request.transferIdsList.toList(), deadline?.timeRemaining(TimeUnit.MILLISECONDS)))
            val delayMillis = state.transferQueryDelayMillis
            if (delayMillis > 0) delay(delayMillis)
            val ids = request.transferIdsList.map { it.lowercase() }.toSet()
            return Spark.QueryTransfersResponse.newBuilder()
                .addAllTransfers(state.knownTransfers.filter { it.id in ids })
                .setOffset(-1)
                .build()
        }

        /** Applies the request to [FakeOperatorState.walletSetting] and answers with the result. */
        override suspend fun updateWalletSetting(request: Spark.UpdateWalletSettingRequest): Spark.UpdateWalletSettingResponse =
            Spark.UpdateWalletSettingResponse.newBuilder().setWalletSetting(state.walletSetting.update(request)).build()

        /** Answers with [FakeOperatorState.walletSetting]. */
        override suspend fun queryWalletSetting(request: Spark.QueryWalletSettingRequest): Spark.QueryWalletSettingResponse =
            Spark.QueryWalletSettingResponse.newBuilder().setWalletSetting(state.walletSetting.setting).build()

        /** Records the request, then answers with [FakeOperatorState.watchtowerRecoveryAnswer], or refuses. */
        override suspend fun recoverWatchtowerExitedLeaf(request: Spark.RecoverWatchtowerExitedLeafRequest,): Spark.RecoverWatchtowerExitedLeafResponse {
            state.recordWatchtowerRecovery(request)
            return state.watchtowerRecoveryAnswer ?: throw StatusException(RECOVERY_REFUSAL)
        }

        /** Names [FakeOperatorState.signingOperatorIds], in index order. */
        override suspend fun getSigningOperatorList(request: com.google.protobuf.Empty): Spark.GetSigningOperatorListResponse {
            val response = Spark.GetSigningOperatorListResponse.newBuilder()
            state.signingOperatorIds.forEachIndexed { index, id ->
                response.putSigningOperators(id, Spark.SigningOperatorInfo.newBuilder().setIndex(index.toLong()).setIdentifier(id).build())
            }
            return response.build()
        }

        /** Records every `initiate_swap_primary_transfer` call and aborts before SSP interaction. */
        override suspend fun initiateSwapPrimaryTransfer(request: Spark.InitiateSwapPrimaryTransferRequest,): Spark.InitiateSwapPrimaryTransferResponse {
            state.recordSwapPrimaryTransfer(request)
            throw StatusException(Status.ABORTED.withDescription("recorded swap primary transfer in fake operator"))
        }

        /** Does what [FakeOperatorState.setStartTransfer] says. */
        override suspend fun startTransferV2(request: Spark.StartTransferRequest): Spark.StartTransferResponse =
            when (val step = state.nextStartTransfer(request)) {
                FakeOperatorState.StartTransfer.Commit -> {
                    val transfer = committedTransfer(request)
                    state.know(transfer)
                    Spark.StartTransferResponse.newBuilder().setTransfer(transfer).build()
                }
                is FakeOperatorState.StartTransfer.CommitThenFail -> {
                    state.know(committedTransfer(request))
                    throw StatusException(step.status)
                }
                is FakeOperatorState.StartTransfer.Fail -> throw StatusException(step.status)
                is FakeOperatorState.StartTransfer.RefuseToken -> {
                    state.failNextVerifications(step.thenVerificationsFail)
                    throw StatusException(UNAUTHENTICATED)
                }
            }

        /** Gives the wallet a pending transfer's leaves ([FakeOperatorState.claim]). */
        override suspend fun claimTransfer(request: Spark.ClaimTransferRequest): Spark.ClaimTransferResponse {
            val transfer = state.claim(request) ?: throw StatusException(Status.NOT_FOUND.withDescription("no such pending transfer"))
            return Spark.ClaimTransferResponse.newBuilder().setTransfer(transfer).build()
        }

        /** Takes the leaves it is handed ([FakeOperatorState.exit]). */
        override suspend fun cooperativeExitV2(request: Spark.CooperativeExitRequest): Spark.CooperativeExitResponse =
            Spark.CooperativeExitResponse.newBuilder().setTransfer(state.exit(request)).build()

        override suspend fun initiatePreimageSwapV3(request: Spark.InitiatePreimageSwapRequest): Spark.InitiatePreimageSwapResponse {
            state.recordPreimageSwap(currentIdempotencyKey().orEmpty())
            val answer = state.preimageSwapAnswer ?: throw StatusException(state.preimageSwapError)
            return Spark.InitiatePreimageSwapResponse.newBuilder().setTransfer(answer).build()
        }

        override fun subscribeToEvents(request: Spark.SubscribeToEventsRequest): Flow<Spark.SubscribeToEventsResponse> {
            val subscription = state.subscription
            return flow {
                emit(Spark.SubscribeToEventsResponse.newBuilder().setConnected(Spark.ConnectedEvent.getDefaultInstance()).build())
                if (subscription is FakeOperatorState.Subscription.Messages) {
                    subscription.messages.forEach { emit(it) }
                    return@flow
                }
                if (subscription == FakeOperatorState.Subscription.HeartbeatThenSilence) {
                    emit(Spark.SubscribeToEventsResponse.newBuilder().setHeartbeat(Spark.HeartbeatEvent.getDefaultInstance()).build())
                }
                if (subscription != FakeOperatorState.Subscription.End) delay(3_000)
            }
        }
    }

    /** Token outputs and metadata, with the operators' 500-identifier limit on metadata queries, and token transactions. */
    private class TokenService(private val state: FakeOperatorState) : SparkTokenServiceGrpcKt.SparkTokenServiceCoroutineImplBase() {
        override suspend fun queryTokenOutputs(request: QueryTokenOutputsRequest): QueryTokenOutputsResponse =
            QueryTokenOutputsResponse.newBuilder().addAllOutputsWithPreviousTransactionData(state.tokenOutputs).build()

        override suspend fun queryTokenMetadata(request: QueryTokenMetadataRequest): QueryTokenMetadataResponse {
            val ids = request.tokenIdentifiersList
            state.recordMetadataRequest(ids.size)
            if (state.failsTokenMetadata) throw StatusException(Status.INTERNAL.withDescription("metadata unavailable"))
            if (ids.size > 500) {
                throw StatusException(Status.INVALID_ARGUMENT.withDescription("too many token identifiers in filter: got ${ids.size}, max 500"))
            }
            return QueryTokenMetadataResponse.newBuilder()
                .addAllTokenMetadata(
                    ids.map { id ->
                        TokenMetadata.newBuilder()
                            .setTokenIdentifier(id)
                            .setTokenName("Spam")
                            .setTokenTicker("SPM")
                            .setMaxSupply(bytes(0, 16).toByteString())
                            .build()
                    },
                )
                .build()
        }

        /** A V3 `broadcast_transaction` records the request and refuses or finalizes it. */
        override suspend fun broadcastTransaction(request: BroadcastTransactionRequest): BroadcastTransactionResponse {
            state.recordBroadcast(request, currentIdempotencyKey())
            val broadcast = state.broadcast as? FakeOperatorState.Broadcast.Finalize ?: throw StatusException(START_REFUSAL)
            val final = finalize(request.partialTokenTransaction).toBuilder()
            broadcast.tamper(final)
            val response = BroadcastTransactionResponse.newBuilder()
                .setFinalTokenTransaction(final)
                .setCommitStatus(CommitStatus.COMMIT_FINALIZED)
            if (request.partialTokenTransaction.tokenInputsCase == PartialTokenTransaction.TokenInputsCase.CREATE_INPUT) {
                response.tokenIdentifier = ByteString.copyFrom(CREATED_TOKEN_IDENTIFIER)
            }
            return response.build()
        }
    }

    /**
     * Starts the operator on an ephemeral port of 127.0.0.1, the address the wallet dials. Bound
     * to the wildcard address instead, the port could be taken for 127.0.0.1 by another local
     * server, which on macOS then gets the wallet's connections (seen once: an HTTP/1.1 answer
     * read as an HTTP/2 frame, FRAME_SIZE_ERROR 4740180 = "HTT"). The Swift fake binds 127.0.0.1 too.
     */
    fun start(state: FakeOperatorState): Server {
        val gate = Gate(state)
        val idempotency = IdempotencyKeys()
        return OkHttpServerBuilder.forPort(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), InsecureServerCredentials.create())
            .addService(ServerInterceptors.intercept(Authn(state), TimeHeadersOnly(state)))
            .addService(ServerInterceptors.intercept(SparkService(state), idempotency, gate))
            .addService(ServerInterceptors.intercept(TokenService(state), idempotency, gate))
            .maxInboundMessageSize(GrpcConnectionManager.MAX_MESSAGE_BYTES)
            .build()
            .start()
    }

    /**
     * The operator's nonce commitments for one signing job: two valid points, which is all the
     * wallet's FROST share needs from them.
     */
    fun operatorCommitments(): Spark.RequestedSigningCommitments {
        val commitment = common.Common.SigningCommitment.newBuilder()
            .setHiding(KeyDerivation.compressedPublicKey(bytes(0x11, 32)).toByteString())
            .setBinding(KeyDerivation.compressedPublicKey(bytes(0x22, 32)).toByteString())
            .build()
        return Spark.RequestedSigningCommitments.newBuilder().putSigningNonceCommitments(OPERATOR_IDENTIFIER, commitment).build()
    }

    /** The identifier the wallet's config gives the fake operator. */
    const val OPERATOR_IDENTIFIER: String = "0000000000000000000000000000000000000000000000000000000000000001"

    /** What `recover_watchtower_exited_leaf` refuses with when no answer is set. */
    val RECOVERY_REFUSAL: Status = Status.FAILED_PRECONDITION.withDescription("the fake operator co-signs no recovery")

    /** The token issuer answers with time headers too, but admits every call. */
    private class TimeHeadersOnly(private val state: FakeOperatorState) : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>,
            headers: Metadata,
            next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> = next.startCall(TimeHeaders(call, state), headers)
    }
}

/** The mnemonic of the fake operators' wallet. */
internal const val FAKE_WALLET_MNEMONIC: String =
    "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

/** The configuration of a regtest wallet whose only operator listens on [port]. */
internal fun fakeOperatorConfig(port: Int): SparkConfig = SparkConfig(
    network = SparkNetwork.REGTEST,
    signingOperators = listOf(
        SigningOperatorConfig(
            address = "http://127.0.0.1:$port",
            identifier = FakeOperator.OPERATOR_IDENTIFIER,
            identityPublicKeyHex = "03dfbdff4b6332c220f8fa2ba8ed496c698ceada563fa01b67d9983bfc5c95e763",
        ),
    ),
    // A scheme OkHttp cannot send: every SSP call fails at once, without retries.
    sspURL = "unreachable://127.0.0.1/graphql",
    sspIdentityPublicKeyHex = "022bf283544b16c0622daecb79422007d167eca6ce9f0c98c0c49833b1f7170bfe",
)

/**
 * Runs [body] against a regtest wallet whose only operator is a [FakeOperator] on a local port.
 * Its SSP is [ssp], or else a URL that cannot be sent to, so any SSP call fails fast offline. A
 * Lightning send asks the SSP again without pausing ([IMMEDIATE_ASKING]).
 */
internal suspend fun <T> withFakeOperator(
    state: FakeOperatorState,
    configure: (SparkConfig) -> SparkConfig = { it },
    ssp: StubSsp? = null,
    body: suspend (SparkWallet) -> T,
): T {
    val server = FakeOperator.start(state)
    try {
        val config = configure(fakeOperatorConfig(server.port))
        val wallet = SparkWallet.fromSigner(
            config = if (ssp == null) config else config.copy(sspURL = ssp.url),
            signer = SparkSigner.fromMnemonic(FAKE_WALLET_MNEMONIC, account = 0),
            sspHttpClient = ssp?.client ?: sspHttpClient(),
        )
        try {
            return withContext(IMMEDIATE_ASKING) { body(wallet) }
        } finally {
            wallet.close()
        }
    } finally {
        // Stopped abruptly rather than gracefully: a handler still writing to a stream the client has
        // reset could hold a graceful shutdown open, and nothing waits on the server.
        server.shutdownNow()
    }
}
