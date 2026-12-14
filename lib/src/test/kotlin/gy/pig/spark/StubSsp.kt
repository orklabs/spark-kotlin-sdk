package gy.pig.spark

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketException
import java.util.UUID
import kotlin.time.Duration

/**
 * A stand-in for the SSP's GraphQL endpoint, answering in-process from [client]'s interceptor (the
 * Swift SDK's URLProtocol stub): nothing leaves the process. It signs a wallet in, and answers
 * every other call with the next of [replies], the last one repeating.
 *
 * @param refusedSignIns Sign-ins to refuse before one goes through.
 */
internal class StubSsp(replies: List<Reply>, private var refusedSignIns: Int = 0) {
    sealed interface Reply {
        /** The request the SSP holds: a send of [invoice], in [status]. */
        data class Held(val invoice: String, val status: String = "TRANSFER_COMPLETED") : Reply

        /** A GraphQL error, named [name] in its extensions. */
        data class GraphQLError(val message: String, val name: String?) : Reply

        /** An HTTP error status. */
        data class HttpStatus(val code: Int) : Reply

        /** `{"data": null}`. */
        data object Empty : Reply

        /** A connection lost before any answer. */
        data object ConnectionLost : Reply

        /** This JSON text, with status 200. */
        data class Json(val text: String) : Reply
    }

    private val script = ArrayDeque(replies)
    private val asked = mutableListOf<String>()
    private val bodyList = mutableListOf<String>()
    private var signInCount = 0

    init {
        require(replies.isNotEmpty())
    }

    val url: String = "https://${UUID.randomUUID()}.ssp.test/graphql"

    /** The wallet's SSP client, answered by this stub. */
    val client: OkHttpClient = sspHttpClient().newBuilder().addInterceptor(Interceptor { chain -> answer(chain.request()) }).build()

    /** The `user_outbound_transfer_external_id` of every call other than a sign-in, in order. */
    val askedTransferIds: List<String> @Synchronized get() = asked.toList()

    /** The body of every call other than a sign-in, in order. */
    val bodies: List<String> @Synchronized get() = bodyList.toList()

    /** How many times a wallet began signing in, refused or not. */
    val signIns: Int @Synchronized get() = signInCount

    @Synchronized
    private fun answer(request: Request): Response {
        val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
        val call = JSONObject(body)
        val query = call.getString("query")
        if ("get_challenge" in query) {
            signInCount++
            if (refusedSignIns > 0) {
                refusedSignIns--
                return respond(request, Reply.GraphQLError("challenge refused", "InvalidInputException"))
            }
            // Three zero bytes, base64url.
            return json(request, data("get_challenge", JSONObject().put("protected_challenge", "AAAA")))
        }
        if ("verify_challenge" in query) {
            val session = JSONObject().put("session_token", "session-$signInCount").put("valid_until", "2099-01-01T00:00:00.000Z")
            return json(request, data("verify_challenge", session))
        }
        asked.add(call.optJSONObject("variables")?.optString("user_outbound_transfer_external_id").orEmpty())
        bodyList.add(body)
        return respond(request, if (script.size > 1) script.removeFirst() else script.first())
    }

    private fun respond(request: Request, reply: Reply): Response = when (reply) {
        is Reply.Held -> {
            val held = JSONObject().put("id", "request").put("encoded_invoice", reply.invoice).put("status", reply.status)
            json(request, data("request_lightning_send", JSONObject().put("request", held)))
        }
        is Reply.GraphQLError -> {
            val error = JSONObject().put("message", reply.message)
            if (reply.name != null) error.put("extensions", JSONObject().put("error_name", reply.name))
            json(request, JSONObject().put("data", JSONObject.NULL).put("errors", JSONArray().put(error)))
        }
        is Reply.HttpStatus -> json(request, JSONObject().put("message", "status ${reply.code}"), code = reply.code)
        Reply.Empty -> json(request, JSONObject().put("data", JSONObject.NULL))
        Reply.ConnectionLost -> throw SocketException("Connection reset")
        is Reply.Json -> text(request, reply.text)
    }

    private fun data(field: String, value: JSONObject): JSONObject = JSONObject().put("data", JSONObject().put(field, value))

    private fun json(request: Request, body: JSONObject, code: Int = 200): Response = text(request, body.toString(), code)

    private fun text(request: Request, body: String, code: Int = 200): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("stub")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()
}

/** Every ask straight after the one before: the asking the tests' wallets do. */
internal val IMMEDIATE_ASKING: LightningSendAsking = LightningSendAsking(reaskDelays = List(5) { Duration.ZERO })
