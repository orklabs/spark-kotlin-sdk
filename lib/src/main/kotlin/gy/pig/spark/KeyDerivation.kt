package gy.pig.spark

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.math.ec.ECPoint
import java.math.BigInteger
import java.nio.ByteBuffer
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * A derived key pair. It prints its public key only, and a serializer that walks fields skips
 * the private one (`@Transient`): a data class prints every byte of a ByteArray property.
 */
internal data class DerivedKey(@Transient val privateKeyData: ByteArray, val publicKeyData: ByteArray,) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DerivedKey) return false
        return privateKeyData.contentEquals(other.privateKeyData)
    }
    override fun hashCode(): Int = privateKeyData.contentHashCode()

    override fun toString(): String = "DerivedKey(publicKey=${publicKeyData.toHexString()})"
}

/**
 * The account's keys. Every secret field is `@Transient`, so a serializer that walks fields by
 * reflection (Gson, say) writes none of them, and it prints as its identity public key only.
 */
internal class KeyDerivation private constructor(@Transient val accountKeyData: ByteArray, @Transient val accountChainCodeData: ByteArray,) {
    companion object {
        const val SPARK_PURPOSE: Int = 8797555
        private const val HARDENED_OFFSET: Long = 0x80000000L

        private val ecSpec = ECNamedCurveTable.getParameterSpec("secp256k1")
        private val curveOrder: BigInteger = ecSpec.n

        val ecDomainParams = ECDomainParameters(ecSpec.curve, ecSpec.g, ecSpec.n, ecSpec.h)

        /**
         * @param validateMnemonic Check the phrase against the BIP-39 English wordlist and
         *   checksum first (throws [SparkError.InvalidMnemonic]). Pass `false` only to load a
         *   phrase that is known to be non-standard.
         * @throws SparkError.InvalidArgument for an account index outside `0..2^31-1`.
         */
        fun fromMnemonic(mnemonic: String, account: Int = 0, passphrase: String = "", validateMnemonic: Boolean = true): KeyDerivation {
            if (validateMnemonic) {
                BIP39.validate(mnemonic)
            }
            checkAccount(account)
            val seed = mnemonicToSeed(mnemonic, passphrase)
            return try {
                fromSeed(seed, account)
            } finally {
                seed.fill(0)
            }
        }

        /**
         * From a BIP-32 seed of 16 to 64 bytes; BIP-39 makes 64 from a mnemonic.
         *
         * @throws SparkError.InvalidArgument for a seed of another size, or an account index
         *   outside `0..2^31-1`.
         */
        fun fromSeed(seed: ByteArray, account: Int): KeyDerivation {
            checkAccount(account)
            if (seed.size !in 16..64) {
                throw SparkError.InvalidArgument("a BIP-32 seed is 16 to 64 bytes, got ${seed.size}")
            }
            val master = hmacSHA512("Bitcoin seed".toByteArray(Charsets.UTF_8), seed)
            val masterKey = master.copyOfRange(0, 32)
            val masterChainCode = master.copyOfRange(32, 64)
            var purposeKey: Pair<ByteArray, ByteArray>? = null
            return try {
                // BIP-32: master key must be in [1, n - 1].
                if (!isValidSecp256k1Scalar(masterKey)) throw SparkError.KeyDerivationFailed

                // m/8797555'
                val purpose = deriveHardened(masterKey, masterChainCode, SPARK_PURPOSE)
                purposeKey = purpose
                // m/8797555'/{account}'
                val accountKey = deriveHardened(purpose.first, purpose.second, account)

                KeyDerivation(accountKey.first, accountKey.second)
            } finally {
                master.fill(0)
                masterKey.fill(0)
                masterChainCode.fill(0)
                purposeKey?.first?.fill(0)
                purposeKey?.second?.fill(0)
            }
        }

        private fun checkAccount(account: Int) {
            // Kotlin's Int tops out at 2^31-1, so only the lower bound needs checking.
            if (account < 0) {
                throw SparkError.InvalidArgument("account index must be between 0 and 2^31-1, got $account")
            }
        }

        /** The keys of the account with this BIP-32 key and chain code. It keeps copies of both. */
        fun fromAccountKey(accountKey: ByteArray, accountChainCode: ByteArray): KeyDerivation {
            if (accountKey.size != 32 || accountChainCode.size != 32) {
                throw SparkError.InvalidArgument(
                    "accountKey and accountChainCode must each be 32 bytes (got ${accountKey.size} and ${accountChainCode.size})",
                )
            }
            if (!isValidSecp256k1Scalar(accountKey)) {
                throw SparkError.InvalidArgument("accountKey is not a valid secp256k1 private key")
            }
            return KeyDerivation(accountKey.copyOf(), accountChainCode.copyOf())
        }

        private fun deriveHardened(key: ByteArray, chainCode: ByteArray, index: Int): Pair<ByteArray, ByteArray> {
            val data = ByteBuffer.allocate(1 + 32 + 4)
            data.put(0x00.toByte())
            data.put(key)
            data.putInt((index.toLong() or HARDENED_OFFSET).toInt())

            val raw = data.array()
            val derived = hmacSHA512(chainCode, raw)
            val il = derived.copyOfRange(0, 32)
            val ir = derived.copyOfRange(32, 64)
            return try {
                // BIP32: childKey = (IL + parentKey) mod n; invalid if IL >= n or childKey == 0.
                val childKey = addPrivateKeys(il, key)
                childKey to ir
            } finally {
                raw.fill(0)
                derived.fill(0)
                il.fill(0)
            }
        }

        private fun addPrivateKeys(a: ByteArray, b: ByteArray): ByteArray {
            if (a.size != 32 || b.size != 32) throw SparkError.KeyDerivationFailed
            val aBig = BigInteger(1, a)
            val bBig = BigInteger(1, b)
            // BIP-32 requires parse256(IL) < n and key != 0.
            if (aBig >= curveOrder || bBig.signum() == 0 || bBig >= curveOrder) {
                throw SparkError.KeyDerivationFailed
            }
            val result = aBig.add(bBig).mod(curveOrder)
            if (result == BigInteger.ZERO) throw SparkError.KeyDerivationFailed

            val bytes = result.toByteArray()
            // Ensure exactly 32 bytes (pad or trim leading zero)
            return when {
                bytes.size == 32 -> bytes
                bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
                else -> ByteArray(32 - bytes.size) + bytes
            }
        }

        fun compressedPublicKey(privateKey: ByteArray): ByteArray {
            if (!isValidSecp256k1Scalar(privateKey)) throw SparkError.KeyDerivationFailed
            val privKeyBig = BigInteger(1, privateKey)
            val point: ECPoint = ecSpec.g.multiply(privKeyBig).normalize()
            return point.getEncoded(true)
        }

        fun mnemonicToSeed(mnemonic: String, passphrase: String): ByteArray {
            val password = java.text.Normalizer.normalize(mnemonic, java.text.Normalizer.Form.NFKD)
            val salt = java.text.Normalizer.normalize("mnemonic$passphrase", java.text.Normalizer.Form.NFKD)
            val passwordChars = password.toCharArray()
            val saltBytes = salt.toByteArray(Charsets.UTF_8)
            val spec = PBEKeySpec(passwordChars, saltBytes, 2048, 512)
            return try {
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
                factory.generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
                passwordChars.fill('\u0000')
                saltBytes.fill(0)
            }
        }
    }

    @Transient val identityPrivateKey: ByteArray
    val identityPublicKey: ByteArray
    val depositPublicKey: ByteArray

    @Transient private val signingKey: ByteArray

    @Transient private val signingChainCode: ByteArray

    @Transient private val depositKey: ByteArray

    @Transient private val staticDepositKey: ByteArray

    @Transient private val staticDepositChainCode: ByteArray

    @Transient private val htlcPreimageKey: ByteArray

    init {
        val identity = deriveHardened(accountKeyData, accountChainCodeData, 0)
        val signing = deriveHardened(accountKeyData, accountChainCodeData, 1)
        val deposit = deriveHardened(accountKeyData, accountChainCodeData, 2)
        val staticDeposit = deriveHardened(accountKeyData, accountChainCodeData, 3)
        val htlcPreimage = deriveHardened(accountKeyData, accountChainCodeData, 4)

        identityPrivateKey = identity.first
        identityPublicKey = compressedPublicKey(identity.first)
        depositPublicKey = compressedPublicKey(deposit.first)
        signingKey = signing.first
        signingChainCode = signing.second
        depositKey = deposit.first
        staticDepositKey = staticDeposit.first
        staticDepositChainCode = staticDeposit.second
        htlcPreimageKey = htlcPreimage.first
    }

    override fun toString(): String = "KeyDerivation(identityPublicKey=${identityPublicKey.toHexString()})"

    fun deriveLeafKey(leafID: String): DerivedKey {
        val hash = sha256(leafID.toByteArray(Charsets.UTF_8))
        val index = ((hash[0].toInt() and 0xFF) shl 24) or
            ((hash[1].toInt() and 0xFF) shl 16) or
            ((hash[2].toInt() and 0xFF) shl 8) or
            (hash[3].toInt() and 0xFF)
        val childIndex = (index.toLong() and 0xFFFFFFFFL) % HARDENED_OFFSET

        val result = deriveHardened(signingKey, signingChainCode, childIndex.toInt())
        return DerivedKey(
            privateKeyData = result.first,
            publicKeyData = compressedPublicKey(result.first),
        )
    }

    /**
     * The static deposit key at hardened child [index], which must be in 0..2^31-1: a negative
     * index set the hardened bit itself, so it named the same child as `index + 2^31` (`-1` that of
     * [Int.MAX_VALUE], [Int.MIN_VALUE] that of `0`).
     */
    fun deriveStaticDepositChildKey(index: Int): DerivedKey {
        if (index < 0) {
            throw SparkError.InvalidArgument("static deposit key index must be between 0 and 2^31-1, got $index")
        }
        val result = deriveHardened(staticDepositKey, staticDepositChainCode, index)
        return DerivedKey(
            privateKeyData = result.first,
            publicKeyData = compressedPublicKey(result.first),
        )
    }

    fun computePreimage(transferID: String): ByteArray = hmacSHA256(htlcPreimageKey, transferID.toByteArray(Charsets.UTF_8))

    fun signECDSA(messageHash: ByteArray, privateKey: ByteArray): ByteArray {
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        val privKeyParams = ECPrivateKeyParameters(BigInteger(1, privateKey), ecDomainParams)
        signer.init(true, privKeyParams)
        val components = signer.generateSignature(messageHash)
        val r = components[0]
        // Ensure low-S
        var s = components[1]
        val halfN = curveOrder.shiftRight(1)
        if (s > halfN) s = curveOrder.subtract(s)
        return derEncode(r, s)
    }

    fun signCompactECDSA(messageHash: ByteArray, privateKey: ByteArray): ByteArray {
        val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
        val privKeyParams = ECPrivateKeyParameters(BigInteger(1, privateKey), ecDomainParams)
        signer.init(true, privKeyParams)
        val components = signer.generateSignature(messageHash)
        val r = components[0]
        var s = components[1]
        val halfN = curveOrder.shiftRight(1)
        if (s > halfN) s = curveOrder.subtract(s)

        val rBytes = toFixedLength(r.toByteArray(), 32)
        val sBytes = toFixedLength(s.toByteArray(), 32)
        return rBytes + sBytes
    }

    private fun toFixedLength(bytes: ByteArray, length: Int): ByteArray = when {
        bytes.size == length -> bytes
        bytes.size > length -> bytes.copyOfRange(bytes.size - length, bytes.size)
        else -> ByteArray(length - bytes.size) + bytes
    }

    private fun derEncode(r: BigInteger, s: BigInteger): ByteArray {
        val rBytes = r.toByteArray()
        val sBytes = s.toByteArray()
        val totalLen = 2 + rBytes.size + 2 + sBytes.size
        val result = ByteArray(2 + totalLen)
        var offset = 0
        result[offset++] = 0x30.toByte()
        result[offset++] = totalLen.toByte()
        result[offset++] = 0x02.toByte()
        result[offset++] = rBytes.size.toByte()
        rBytes.copyInto(result, offset)
        offset += rBytes.size
        result[offset++] = 0x02.toByte()
        result[offset++] = sBytes.size.toByte()
        sBytes.copyInto(result, offset)
        return result
    }
}
