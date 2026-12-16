package gy.pig.spark

import io.grpc.Server
import kotlinx.coroutines.withContext
import spark.Spark

/**
 * The transfer an operator stores for a start call: the request's leaves, sent by its owner to its
 * receiver.
 */
internal fun committedTransfer(request: Spark.StartTransferRequest): Spark.Transfer = storedTransfer(
    id = request.transferId,
    sender = request.ownerIdentityPublicKey.toByteArray(),
    leaves = request.transferPackage.leavesToSendList.map { it.leafId to request.receiverIdentityPublicKey.toByteArray() },
    status = Spark.TransferStatus.TRANSFER_STATUS_COMPLETED,
)

/**
 * A transfer as an operator returns it: `senders` and `receivers` filled in, each leaf tied to its
 * receiver's edge, and the deprecated single-party fields set as well.
 */
// The deprecated fields are set because operators still fill them in.
@Suppress("DEPRECATION")
internal fun storedTransfer(
    id: String,
    sender: ByteArray,
    leaves: List<Pair<String, ByteArray>>,
    status: Spark.TransferStatus,
    sparkInvoice: String = "",
): Spark.Transfer {
    val receiverIds = linkedMapOf<String, String>()
    val receivers = mutableListOf<Spark.TransferReceiver>()
    for ((_, receiver) in leaves) {
        val key = receiver.toHexString()
        if (key in receiverIds) continue
        val receiverId = "receiver-${receivers.size + 1}"
        receiverIds[key] = receiverId
        receivers.add(Spark.TransferReceiver.newBuilder().setId(receiverId).setIdentityPublicKey(receiver.toByteString()).build())
    }
    return Spark.Transfer.newBuilder()
        .setId(id)
        .setSenderIdentityPublicKey(sender.toByteString())
        .addSenders(Spark.TransferSender.newBuilder().setId("sender-1").setIdentityPublicKey(sender.toByteString()))
        .setReceiverIdentityPublicKey((leaves.firstOrNull()?.second ?: ByteArray(0)).toByteString())
        .addAllReceivers(receivers)
        .addAllLeaves(
            leaves.map { (leafId, receiver) ->
                Spark.TransferLeaf.newBuilder()
                    .setLeaf(Spark.TreeNode.newBuilder().setId(leafId))
                    .setTransferSenderId("sender-1")
                    .setTransferReceiverId(receiverIds.getValue(receiver.toHexString()))
                    .build()
            },
        )
        .setStatus(status)
        .setSparkInvoice(sparkInvoice)
        .setNetwork(Spark.Network.REGTEST)
        .setType(Spark.TransferType.TRANSFER)
        .build()
}

/**
 * Runs [body] against a regtest wallet whose operators are [FakeOperator]s serving [states], the
 * first as the coordinator, which names them all as the signing operators. With two or more, a
 * send's key tweak splits into a share each, as FROST takes no threshold below 2. The wallet's SSP
 * is [ssp], or else unreachable.
 */
internal suspend fun <T> withFakeOperators(states: List<FakeOperatorState>, ssp: StubSsp? = null, body: suspend (SparkWallet) -> T): T {
    val ids = states.indices.map { "%064x".format(it + 1) }
    for (state in states) state.signingOperatorIds = ids
    val servers = mutableListOf<Server>()
    try {
        for (state in states) servers.add(FakeOperator.start(state))
        val config = fakeOperatorConfig(servers.first().port).copy(
            signingOperators = servers.zip(ids).map { (server, id) ->
                SigningOperatorConfig(
                    address = "http://127.0.0.1:${server.port}",
                    identifier = id,
                    identityPublicKeyHex = "03dfbdff4b6332c220f8fa2ba8ed496c698ceada563fa01b67d9983bfc5c95e763",
                )
            },
            signingThreshold = SparkConfig.defaultThreshold(ids.size),
        )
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
        for (server in servers) server.shutdownNow()
    }
}
