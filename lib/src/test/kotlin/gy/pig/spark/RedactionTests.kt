package gy.pig.spark

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.spark_frost.AdaptorSignatureResult
import uniffi.spark_frost.KeyPackage
import uniffi.spark_frost.NonceResult
import uniffi.spark_frost.SecretShareResult
import uniffi.spark_frost.SigningCommitment
import uniffi.spark_frost.SigningNonce
import uniffi.spark_frost.VerifiableSecretShareResult
import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/**
 * No rendering may show key material: `toString()`, which a data class gives every byte of a
 * ByteArray property, and serializers that walk fields by reflection, such as Gson. Ported from
 * the Swift SDK's `RedactionTests.swift`, where `dump` and `Mirror` are the renderings.
 */
class RedactionTests {

    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        /** The packages a field-walking serializer is followed into: the SDK's, Kotlin's and the FFI's. */
        val WALKED = listOf("gy.pig.spark.", "kotlin.", "uniffi.")
    }

    private fun walked(type: Class<*>): Boolean = WALKED.any { type.name.startsWith(it) }

    /**
     * What a serializer that walks fields by reflection (Gson, say) reaches from [root]: every
     * field that is neither static nor transient, followed into the SDK's, Kotlin's and the FFI's
     * objects, with byte arrays as hex and strings as they are. Other objects are only named: the
     * keys live in the SDK's own.
     */
    private fun reflectionDump(root: Any): String {
        val out = StringBuilder()
        val seen = IdentityHashMap<Any, Unit>()
        fun walk(value: Any?) {
            when {
                value == null -> out.append("null")
                value is ByteArray -> out.append(value.toHexString())
                value is CharSequence || value is Number || value is Boolean -> out.append(value)
                seen.put(value, Unit) != null -> out.append("<seen>")
                value is Array<*> -> value.forEach {
                    walk(it)
                    out.append(',')
                }
                value is Iterable<*> -> value.forEach {
                    walk(it)
                    out.append(',')
                }
                value is Map<*, *> -> value.forEach { (key, item) ->
                    walk(key)
                    out.append('=')
                    walk(item)
                    out.append(',')
                }
                !walked(value.javaClass) -> out.append(value.javaClass.name)
                else -> {
                    var type: Class<*>? = value.javaClass
                    while (type != null && walked(type)) {
                        for (field in type.declaredFields) {
                            if (Modifier.isStatic(field.modifiers) || Modifier.isTransient(field.modifiers)) continue
                            field.isAccessible = true
                            out.append(field.name).append('=')
                            walk(field.get(value))
                            out.append('\n')
                        }
                        type = type.superclass
                    }
                }
            }
        }
        walk(root)
        return out.toString()
    }

    /** Whether [text] shows [secret]: as hex, or as a data class prints a ByteArray. */
    private fun shows(secret: ByteArray, text: String): Boolean = text.lowercase().contains(secret.toHexString()) || text.contains(secret.joinToString(", "))

    @Test
    fun aWalletAndASignerShowTheirIdentityPublicKeyAndNothingElse() = runBlocking {
        val wallet = SparkWallet.fromMnemonic(config = fakeOperatorConfig(port = 1), mnemonic = MNEMONIC, account = 0)
        val keys = KeyDerivation.fromMnemonic(MNEMONIC, account = 0)
        val signer = SparkSigner.fromMnemonic(MNEMONIC, account = 0)
        val account = signer.exportAccountKey()
        val secrets = listOf(
            account.copyOfRange(0, 32),
            account.copyOfRange(32, 64),
            keys.identityPrivateKey,
            keys.accountKeyData,
            keys.accountChainCodeData,
            signer.deriveStaticDepositKey(0),
            signer.generatePreimage("transfer"),
            signer.deriveLeafSigningKeyPair("leaf").first,
        )
        val identity = wallet.identityPublicKeyHex
        try {
            for (value in listOf<Any>(wallet, signer, keys)) {
                val printed = value.toString()
                assertTrue("${value.javaClass.simpleName} prints no identity key: $printed", printed.contains(identity))
                for (text in listOf(printed, reflectionDump(value))) {
                    for (secret in secrets) {
                        assertFalse("${value.javaClass.simpleName} shows a secret: $text", shows(secret, text))
                    }
                }
            }
            assertEquals("SparkWallet(identityPublicKey=$identity)", wallet.toString())
            assertEquals("SparkSigner(identityPublicKey=$identity)", signer.toString())
            assertEquals("KeyDerivation(identityPublicKey=$identity)", keys.toString())
        } finally {
            wallet.close()
        }
    }

    @Test
    fun keyPackagesNoncesAdaptorKeysAndSecretSharesPrintNoneOfTheirSecrets() {
        val secret = bytes(0xAB, 32)
        val point2 = bytes(0x02, 33)
        val point3 = bytes(0x03, 33)
        val nonce = SigningNonce(hiding = secret, binding = secret)
        val keyPackage = KeyPackage(secretKey = secret, publicKey = point2, verifyingKey = point3)
        val derived = DerivedKey(privateKeyData = secret, publicKeyData = point2)
        val values = listOf<Any>(
            keyPackage,
            nonce,
            NonceResult(nonce = nonce, commitment = SigningCommitment(hiding = point2, binding = point3)),
            AdaptorSignatureResult(signature = bytes(0x04, 64), adaptorPrivateKey = secret),
            SecretShareResult(threshold = 2u, index = 1u, share = secret),
            VerifiableSecretShareResult(threshold = 2u, index = 1u, share = secret, proofs = listOf(bytes(0x05, 33))),
            derived,
        )
        for (value in values) {
            val printed = value.toString()
            assertFalse("${value.javaClass.simpleName} prints its secret: $printed", shows(secret, printed))
            // 0xAB as a data class prints a byte.
            assertFalse("${value.javaClass.simpleName} prints a secret byte: $printed", printed.contains("-85"))
        }
        // The SDK's own key pair keeps its private key from field-walking serializers too.
        assertFalse(reflectionDump(derived), shows(secret, reflectionDump(derived)))
        // The public parts stay visible.
        assertEquals("KeyPackage(secretKey=<redacted>, publicKey=${point2.toHexString()}, verifyingKey=${point3.toHexString()})", keyPackage.toString())
        assertEquals("DerivedKey(publicKey=${point2.toHexString()})", derived.toString())
        assertEquals("SecretShareResult(threshold=2, index=1, share=<redacted>)", values[4].toString())
    }

    /** As the reference SDK's `toJSON`: a logger that prints the wallet must not throw. */
    @Test
    fun aWalletWhoseCustomSignerCannotGiveItsKeyStillPrints() = runBlocking {
        class FailingSigner(private val inner: SparkSigner) : SparkSignerProtocol by inner {
            var fails = false
            override val identityPublicKey: ByteArray
                get() {
                    check(!fails) { "the hardware key is unavailable" }
                    return inner.identityPublicKey
                }
        }
        val signer = FailingSigner(SparkSigner.fromMnemonic(MNEMONIC))
        val wallet = SparkWallet.fromSigner(config = fakeOperatorConfig(port = 1), signer = signer)
        try {
            assertTrue(wallet.toString().startsWith("SparkWallet(identityPublicKey=02") || wallet.toString().startsWith("SparkWallet(identityPublicKey=03"))
            signer.fails = true
            assertEquals("SparkWallet()", wallet.toString())
        } finally {
            signer.fails = false
            wallet.close()
        }
    }

    /** Negative control: the walker does see what is not transient, so a pass means something. */
    @Test
    fun theReflectionWalkerSeesKeysThatAreNotTransient() {
        val secret = bytes(0xAB, 32)
        assertTrue(shows(secret, reflectionDump(KeyPackage(secretKey = secret, publicKey = bytes(0x02, 33), verifyingKey = bytes(0x03, 33)))))
        // And a data class without an override prints every byte.
        assertTrue(shows(secret, SigningCommitment(hiding = secret, binding = secret).toString()))
    }
}
