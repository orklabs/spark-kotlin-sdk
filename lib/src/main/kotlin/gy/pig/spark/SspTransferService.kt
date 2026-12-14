package gy.pig.spark

import org.json.JSONObject

public suspend fun SparkWallet.getTransferFromSsp(id: String): TransferWithUserRequest? = getTransfersFromSsp(ids = listOf(id)).firstOrNull()

public suspend fun SparkWallet.getTransfersFromSsp(ids: List<String>): List<TransferWithUserRequest> {
    val response = sspClient.executeRaw(
        query = GraphQLQueries.GET_TRANSFERS,
        variables = mapOf("transfer_spark_ids" to ids),
    )

    val transfers = response.optJSONArray("transfers") ?: return emptyList()
    return (0 until transfers.length()).mapNotNull { i ->
        parseTransferWithUserRequest(transfers.getJSONObject(i))
    }
}

internal fun parseTransferWithUserRequest(json: JSONObject): TransferWithUserRequest? {
    val sparkId = json.stringOrNull("transfer_spark_id") ?: return null
    if (sparkId.isEmpty()) return null

    val totalAmountSats = parseSspCurrencyAmountSats(json.optJSONObject("transfer_total_amount"))

    var userRequest: UserRequest? = null
    val reqJson = json.optJSONObject("transfer_user_request")
    if (reqJson != null) {
        val typename = reqJson.stringOrNull("__typename").orEmpty()
        if (typename.isNotEmpty()) {
            userRequest = parseUserRequest(reqJson, typename)
        }
    }

    return TransferWithUserRequest(
        sparkId = sparkId,
        totalAmountSats = totalAmountSats,
        userRequest = userRequest,
    )
}

/**
 * Parse an aliased SSP `CurrencyAmount` (`currency_amount_original_value` /
 * `currency_amount_original_unit`) into sats without overflow; returns `null` when absent,
 * negative, non-whole, or in an unsupported unit.
 */
internal fun parseSspCurrencyAmountSats(amount: JSONObject?): Long? {
    if (amount == null) return null
    val value = wholeNonNegativeLong(amount.opt("currency_amount_original_value")) ?: return null
    return when (amount.stringOrNull("currency_amount_original_unit")) {
        "SATOSHI" -> value
        "MILLISATOSHI" -> value / 1000L + if (value % 1000L == 0L) 0L else 1L
        else -> null
    }
}

private fun parseUserRequest(json: JSONObject, typename: String): UserRequest = when (typename) {
    "LightningReceiveRequest" -> {
        var encodedInvoice: String? = null
        var paymentHash: String? = null
        var amountSats: Long? = null
        var memo: String? = null

        val invoiceObj = json.optJSONObject("lightning_receive_request_invoice")
        if (invoiceObj != null) {
            encodedInvoice = invoiceObj.stringOrNull("invoice_encoded_invoice")
            paymentHash = invoiceObj.stringOrNull("invoice_payment_hash")
            memo = invoiceObj.stringOrNull("invoice_memo")
            amountSats = parseSspCurrencyAmountSats(invoiceObj.optJSONObject("invoice_amount"))
        }

        UserRequest.LightningReceive(
            LightningReceiveInfo(
                id = json.stringOrNull("lightning_receive_request_id").orEmpty(),
                status = json.stringOrNull("lightning_receive_request_status").orEmpty(),
                encodedInvoice = encodedInvoice,
                paymentHash = paymentHash,
                amountSats = amountSats,
                memo = memo,
                paymentPreimage = json.stringOrNull("lightning_receive_request_payment_preimage"),
            )
        )
    }

    "LightningSendRequest" -> {
        val feeSats = parseSspCurrencyAmountSats(json.optJSONObject("lightning_send_request_fee"))

        UserRequest.LightningSend(
            LightningSendInfo(
                id = json.stringOrNull("lightning_send_request_id").orEmpty(),
                status = json.stringOrNull("lightning_send_request_status").orEmpty(),
                encodedInvoice = json.stringOrNull("lightning_send_request_encoded_invoice"),
                feeSats = feeSats,
                idempotencyKey = json.stringOrNull("lightning_send_request_idempotency_key"),
                paymentPreimage = json.stringOrNull("lightning_send_request_payment_preimage"),
            )
        )
    }

    "CoopExitRequest" -> UserRequest.CoopExit(
        CoopExitInfo(
            id = json.stringOrNull("coop_exit_request_id").orEmpty(),
            status = json.stringOrNull("coop_exit_request_status").orEmpty(),
            coopExitTxid = json.stringOrNull("coop_exit_request_coop_exit_txid"),
        )
    )

    "LeavesSwapRequest" -> UserRequest.LeavesSwap(
        LeavesSwapInfo(
            id = json.stringOrNull("leaves_swap_request_id").orEmpty(),
            status = json.stringOrNull("leaves_swap_request_status").orEmpty(),
        )
    )

    "ClaimStaticDeposit" -> UserRequest.ClaimStaticDeposit(
        ClaimStaticDepositInfo(
            id = json.stringOrNull("claim_static_deposit_id").orEmpty(),
            status = json.stringOrNull("claim_static_deposit_status").orEmpty(),
            transactionId = json.stringOrNull("claim_static_deposit_transaction_id"),
            outputIndex = if (json.has("claim_static_deposit_output_index") && !json.isNull("claim_static_deposit_output_index")) {
                wholeNonNegativeLong(json.opt("claim_static_deposit_output_index"))?.takeIf { it <= Int.MAX_VALUE }?.toInt()
            } else {
                null
            },
        )
    )

    else -> UserRequest.Unknown(typename)
}
