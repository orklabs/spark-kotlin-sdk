@file:OptIn(ExperimentalUnsignedTypes::class)

package gy.pig.spark

import android.util.Base64
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal fun String.hexToByteArray(): ByteArray {
    val hex = if (startsWith("0x")) substring(2) else this
    check(hex.length % 2 == 0) { "Hex string must have even length" }
    return ByteArray(hex.length / 2) { i ->
        val index = i * 2
        ((Character.digit(hex[index], 16) shl 4) + Character.digit(hex[index + 1], 16)).toByte()
    }
}

internal fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

/** The gRPC status of a failed call, in whichever form grpc-kotlin or grpc-java raised it; `null` for any other error. */
internal val Throwable.grpcStatus: Status?
    get() = when (this) {
        is StatusException -> status
        is StatusRuntimeException -> status
        else -> null
    }

/**
 * Strict hex decoding: `null` for an odd length or any non-hex character (Swift's
 * `Data(hexString:)`). Use it for bytes that come from a server or a caller; the lenient
 * [hexToByteArray] silently maps invalid characters to garbage.
 */
internal fun String.hexToBytesOrNull(): ByteArray? {
    val hex = if (startsWith("0x")) substring(2) else this
    if (hex.length % 2 != 0) return null
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = asciiHexDigit(hex[2 * i])
        val lo = asciiHexDigit(hex[2 * i + 1])
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private fun asciiHexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

/**
 * The string at [key], or `null` when it is missing, JSON `null`, or not a string — Swift's
 * `json[key] as? String`. (`JSONObject.optString` returns `"null"` for a JSON null.)
 */
internal fun JSONObject.stringOrNull(key: String): String? = opt(key) as? String

/** Largest double below which every whole value is exactly representable (2^53). */
private const val MAX_EXACT_WHOLE_DOUBLE: Double = 9_007_199_254_740_992.0

/**
 * A whole, non-negative JSON number — the value of a GraphQL `Long` field — or `null`.
 *
 * `JSONObject.getLong` is too lenient for amounts: it truncates `12.5`, parses the string
 * `"12"`, and saturates `1e19` to `Long.MAX_VALUE`. Here only whole values in
 * `0..Long.MAX_VALUE` are accepted, like Swift's exact `as? Int64`: Android's org.json yields
 * `Int`/`Long` for integer literals in range and `Double` for anything written with a fraction
 * or exponent (or beyond `Long`), which counts only when it is whole and exactly representable
 * (`1500.0` yes, `12.5` and `1e19` no). `BigInteger`/`BigDecimal` cover other org.json builds.
 */
internal fun wholeNonNegativeLong(value: Any?): Long? {
    val whole = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is BigInteger -> if (value.bitLength() < Long.SIZE_BITS) value.toLong() else null
        is Double -> if (value.isFinite() && value >= 0.0 && value <= MAX_EXACT_WHOLE_DOUBLE && value % 1.0 == 0.0) value.toLong() else null
        is BigDecimal -> try {
            value.longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
        else -> null
    }
    return whole?.takeIf { it >= 0 }
}

/**
 * Run a best-effort step (Swift's `try?`): any failure is swallowed and reported as `null`,
 * except coroutine cancellation, which is always propagated.
 */
internal inline fun <T> bestEffort(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

internal fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

internal fun hmacSHA512(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA512")
    mac.init(SecretKeySpec(key, "HmacSHA512"))
    return mac.doFinal(data)
}

internal fun hmacSHA256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

internal fun decodeBase64URL(string: String): ByteArray? = try {
    Base64.decode(string, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
} catch (_: Exception) {
    null
}

/** Parse ISO 8601 date strings with various fractional second formats and timezone offsets. */
internal fun parseISODate(dateStr: String): java.util.Date = parseISODateOrNull(dateStr) ?: java.util.Date(System.currentTimeMillis() + 3600_000)

/** [parseISODate] without the "one hour from now" fallback: `null` when the string does not parse. */
internal fun parseISODateOrNull(dateStr: String): java.util.Date? {
    val trimmed = dateStr.trim()
    val match = ISO_DATE_PATTERN.matchEntire(trimmed) ?: return null
    val dateTime = match.groupValues[1]
    val fraction = match.groupValues[2]
    val tz = match.groupValues[3]
    val millis = when {
        fraction.isEmpty() -> "000"
        fraction.length >= 3 -> fraction.substring(0, 3)
        else -> fraction.padEnd(3, '0')
    }
    val normalizedTz = when {
        tz.equals("Z", ignoreCase = true) -> "+0000"
        tz.length == 6 && tz[3] == ':' -> tz.substring(0, 3) + tz.substring(4, 6)
        else -> tz
    }
    val normalized = "$dateTime.$millis$normalizedTz"
    val formatter = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", java.util.Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
        isLenient = false
    }
    val position = java.text.ParsePosition(0)
    val parsed = formatter.parse(normalized, position) ?: return null
    return parsed.takeIf { position.index == normalized.length }
}

private val ISO_DATE_PATTERN = Regex(
    "^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2})(?:\\.(\\d+))?(Z|z|[+-]\\d{2}:?\\d{2})$",
)

// MARK: - BIP-340 Tagged Hash

internal class SparkHasher(tag: List<String>) {
    private val buffer = java.io.ByteArrayOutputStream()

    init {
        // Serialize the tag: for each component, 8-byte BE length + UTF-8 bytes
        val tagStream = java.io.ByteArrayOutputStream()
        for (component in tag) {
            val componentBytes = component.toByteArray(Charsets.UTF_8)
            tagStream.write(ByteBuffer.allocate(8).putLong(componentBytes.size.toLong()).array())
            tagStream.write(componentBytes)
        }
        // BIP-340 tagged hash: tagHash = SHA256(serializedTag), then prefix with tagHash || tagHash
        val tagHash = sha256(tagStream.toByteArray())
        buffer.write(tagHash)
        buffer.write(tagHash)
    }

    fun addBytes(value: ByteArray) {
        buffer.write(ByteBuffer.allocate(8).putLong(value.size.toLong()).array())
        buffer.write(value)
    }

    fun addString(value: String) {
        addBytes(value.toByteArray(Charsets.UTF_8))
    }

    fun addUint32(value: UInt) {
        // Promoted to uint64 big-endian per TS SDK
        val valBytes = ByteBuffer.allocate(8).putLong(value.toLong()).array()
        addBytes(valBytes)
    }

    fun addUint64(value: ULong) {
        val valBytes = ByteBuffer.allocate(8).putLong(value.toLong()).array()
        addBytes(valBytes)
    }

    fun addMapStringToBytes(map: Map<String, ByteArray>) {
        addUint64(map.size.toULong())
        // Sort by raw UTF-8 byte order (not Kotlin's UTF-16 String ordering) so the
        // resulting tagged hash matches the Swift reference and the server for any
        // key. Identical to natural ordering for the ASCII hex operator ids used today.
        val sorted = map.entries.sortedWith { a, b ->
            val ka = a.key.toByteArray(Charsets.UTF_8)
            val kb = b.key.toByteArray(Charsets.UTF_8)
            for (i in 0 until minOf(ka.size, kb.size)) {
                val cmp = (ka[i].toInt() and 0xFF) - (kb[i].toInt() and 0xFF)
                if (cmp != 0) return@sortedWith cmp
            }
            ka.size - kb.size
        }
        for ((key, value) in sorted) {
            addBytes(key.toByteArray(Charsets.UTF_8))
            addBytes(value)
        }
    }

    fun hash(): ByteArray = sha256(buffer.toByteArray())
}

// MARK: - Secp256k1 Scalar Arithmetic

private val SECP256K1_N = ulongArrayOf(
    0xBFD25E8CD0364141uL,
    0xBAAEDCE6AF48A03BuL,
    0xFFFFFFFFFFFFFFFEuL,
    0xFFFFFFFFFFFFFFFFuL,
)

private fun parseScalar(data: ByteArray): ULongArray {
    val limbs = ULongArray(4)
    for (i in 0 until 4) {
        var v = 0uL
        for (j in 0 until 8) {
            v = (v shl 8) or (data[i * 8 + j].toUByte().toULong())
        }
        limbs[3 - i] = v
    }
    return limbs
}

private fun serializeScalar(limbs: ULongArray): ByteArray {
    val output = ByteArray(32)
    for (i in 0 until 4) {
        val v = limbs[3 - i]
        for (j in 0 until 8) {
            output[i * 8 + j] = ((v shr (56 - j * 8)) and 0xFFuL).toByte()
        }
    }
    return output
}

private fun subBorrow(x: ULong, y: ULong): ULong {
    val nx = x.inv()
    return ((nx and y) or ((nx or y) and (x - y))) shr 63
}

private fun addCarry(x: ULong, y: ULong): ULong = ((x and y) or ((x or y) and (x + y).inv())) shr 63

/** Whether [limbs] represents an unsigned 256-bit integer strictly less than secp256k1's curve order `n`. */
private fun isBelowOrder(limbs: ULongArray): Boolean {
    var borrow = 0uL
    for (i in 0 until 4) {
        val d1 = limbs[i] - SECP256K1_N[i]
        val b1 = subBorrow(limbs[i], SECP256K1_N[i])
        val b2 = subBorrow(d1, borrow)
        borrow = b1 or b2
    }
    return borrow != 0uL
}

/** Whether [bytes] is a valid non-zero 32-byte secp256k1 scalar (`1 <= scalar < n`). */
internal fun isValidSecp256k1Scalar(bytes: ByteArray): Boolean {
    if (bytes.size != 32) return false
    var anyNonZero = 0
    for (b in bytes) anyNonZero = anyNonZero or (b.toInt() and 0xFF)
    if (anyNonZero == 0) return false
    val limbs = parseScalar(bytes)
    return try {
        isBelowOrder(limbs)
    } finally {
        limbs.fill(0uL)
    }
}

/** Whether [bytes] is a 32-byte scalar strictly less than secp256k1's order `n` (zero permitted). */
internal fun isScalarBelowSecp256k1Order(bytes: ByteArray): Boolean {
    if (bytes.size != 32) return false
    val limbs = parseScalar(bytes)
    return try {
        isBelowOrder(limbs)
    } finally {
        limbs.fill(0uL)
    }
}

/** Compute (a - b) mod n over the secp256k1 curve order in fixed-width, branchless arithmetic. */
internal fun subtractPrivateKeys(a: ByteArray, b: ByteArray): ByteArray {
    if (a.size != 32 || b.size != 32) {
        throw SparkError.InvalidArgument("secp256k1 scalars must be 32 bytes (got ${a.size} and ${b.size})")
    }
    val aLimbs = parseScalar(a)
    val bLimbs = parseScalar(b)
    val diff = ULongArray(4)
    val result = ULongArray(4)
    return try {
        if (!isBelowOrder(aLimbs) || !isBelowOrder(bLimbs)) {
            throw SparkError.InvalidArgument("secp256k1 scalar out of range [0, n)")
        }

        // Compute diff = a - b (mod 2^256) with borrow in {0, 1}.
        var borrow = 0uL
        for (i in 0 until 4) {
            val d1 = aLimbs[i] - bLimbs[i]
            val b1 = subBorrow(aLimbs[i], bLimbs[i])
            val d2 = d1 - borrow
            val b2 = subBorrow(d1, borrow)
            diff[i] = d2
            borrow = b1 or b2
        }

        // If a < b (borrow == 1), add n back branchlessly; if a >= b (including a == b), add 0.
        val mask = 0uL - borrow
        var carry = 0uL
        for (i in 0 until 4) {
            val addend = SECP256K1_N[i] and mask
            val s1 = diff[i] + addend
            val c1 = addCarry(diff[i], addend)
            val s2 = s1 + carry
            val c2 = addCarry(s1, carry)
            result[i] = s2
            carry = c1 or c2
        }

        serializeScalar(result)
    } finally {
        aLimbs.fill(0uL)
        bLimbs.fill(0uL)
        diff.fill(0uL)
        result.fill(0uL)
    }
}
