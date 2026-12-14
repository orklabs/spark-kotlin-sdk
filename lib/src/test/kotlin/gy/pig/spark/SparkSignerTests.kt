package gy.pig.spark

import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * The keys a [SparkSigner] hands out are copies, as the reference SDK's signer hands out copies
 * since 0.17.0. A host app that zeroes a buffer once done with it, as the SDK's docs ask for an
 * exported account key, must not zero the signer's own key.
 */
class SparkSignerTests {

    private val messageHash = ByteArray(32) { it.toByte() }

    /** Whether [compactSignature] (r || s) signs [messageHash] under [publicKey]. */
    private fun verifies(publicKey: ByteArray, compactSignature: ByteArray): Boolean {
        val curve = CustomNamedCurves.getByName("secp256k1")
        val domain = ECDomainParameters(curve.curve, curve.g, curve.n, curve.h)
        val verifier = ECDSASigner()
        verifier.init(false, ECPublicKeyParameters(curve.curve.decodePoint(publicKey), domain))
        return verifier.verifySignature(
            messageHash,
            BigInteger(1, compactSignature.copyOfRange(0, 32)),
            BigInteger(1, compactSignature.copyOfRange(32, 64)),
        )
    }

    @Test
    fun zeroingAKeyTheSignerHandedOutLeavesTheSignerAsItWas() {
        val signer = SparkSigner.fromMnemonic(MnemonicValidationTests.VECTOR_12A)
        val identityPublicKey = signer.identityPublicKey.copyOf()
        val depositPublicKey = signer.depositPublicKey.copyOf()
        val identityPrivateKey = signer.deriveIdentityPrivateKey().copyOf()
        val accountKey = signer.exportAccountKey().copyOf()

        signer.identityPublicKey.fill(0)
        signer.depositPublicKey.fill(0)
        signer.deriveIdentityPrivateKey().fill(0)
        signer.exportAccountKey().fill(0)

        assertArrayEquals(identityPublicKey, signer.identityPublicKey)
        assertArrayEquals(depositPublicKey, signer.depositPublicKey)
        assertArrayEquals(identityPrivateKey, signer.deriveIdentityPrivateKey())
        assertArrayEquals(accountKey, signer.exportAccountKey())
        // It still signs with its own identity key.
        assertTrue(verifies(identityPublicKey, signer.signCompactWithIdentityKey(messageHash)))
        assertNotSame(signer.identityPublicKey, signer.identityPublicKey)
    }

    @Test
    fun zeroingTheAccountKeyASignerWasBuiltFromLeavesTheSignerAsItWas() {
        val exported = SparkSigner.fromMnemonic(MnemonicValidationTests.VECTOR_12A).exportAccountKey()
        val accountKey = exported.copyOfRange(0, 32)
        val chainCode = exported.copyOfRange(32, 64)
        val signer = SparkSigner.fromAccountKey(accountKey, chainCode)
        val identityPublicKey = signer.identityPublicKey

        accountKey.fill(0)
        chainCode.fill(0)

        // The export is the wallet's backup: it must still be this account's key.
        assertArrayEquals(exported, signer.exportAccountKey())
        assertArrayEquals(exported, SparkWallet.fromSigner(signer = signer).exportAccountKey())
        assertArrayEquals(identityPublicKey, signer.identityPublicKey)
    }
}
