package gy.pig.spark.r8smoke

import com.google.protobuf.ByteString
import common.Common
import gy.pig.spark.SigningOperatorConfig
import gy.pig.spark.SparkConfig
import gy.pig.spark.SparkError
import gy.pig.spark.SparkNetwork
import gy.pig.spark.SparkWallet
import gy.pig.spark.decodeBech32mTokenIdentifier
import gy.pig.spark.encodeBech32mTokenIdentifier
import gy.pig.spark.getLightningSendFeeEstimate
import gy.pig.spark.getSparkAddress
import gy.pig.spark.send
import gy.pig.spark.viewerIdentityPublicKey
import gy.pig.spark.withdraw
import kotlinx.coroutines.runBlocking
import spark.Spark
import spark_authn.SparkAuthn
import spark_token.PartialTokenTransaction
import uniffi.spark_frost.KeyPackage
import uniffi.spark_frost.decryptEcies
import uniffi.spark_frost.encryptEcies
import uniffi.spark_frost.frostNonce
import uniffi.spark_frost.getPublicKeyBytes
import uniffi.spark_frost.randomSecretKeyBytes
import uniffi.spark_frost.signFrost
import java.security.MessageDigest

/**
 * Exercises every reflection-, native-, protobuf-, gRPC-, and crypto-sensitive path of
 * `spark-kotlin-sdk` inside a minified release APK (`isMinifyEnabled = true`) to verify that
 * `:lib`'s `consumer-rules.pro` is self-sufficient.
 */
object SmokeExercise {
    private const val TEST_MNEMONIC =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    @JvmStatic
    fun runAll(): String {
        val config = SparkConfig(
            network = SparkNetwork.REGTEST,
            signingOperators = listOf(
                SigningOperatorConfig(
                    address = "http://127.0.0.1:1",
                    identifier = "0000000000000000000000000000000000000000000000000000000000000001",
                    identityPublicKeyHex = "02" + "11".repeat(32),
                ),
            ),
            signingThreshold = 1u,
        )

        val wallet = SparkWallet.fromMnemonic(config = config, mnemonic = TEST_MNEMONIC)
        val address = wallet.getSparkAddress()
        check(address.startsWith("sparkrt1")) { "Unexpected Spark address: $address" }

        val exported = wallet.exportAccountKey()
        check(exported.size == 64) { "Unexpected account key length: ${exported.size}" }
        val restored = SparkWallet.fromAccountKey(config = config, accountKey = exported)
        check(restored.getSparkAddress() == address) { "Restored wallet address mismatch" }

        val viewer = SparkWallet.viewerIdentityPublicKey(TEST_MNEMONIC, SparkNetwork.REGTEST)
        check(viewer.length == 66) { "Unexpected viewer key length: ${viewer.length}" }

        // BouncyCastle ECDSA identity signing.
        val digest = MessageDigest.getInstance("SHA-256").digest("r8-smoke-check".toByteArray())
        val sig = wallet.signWithIdentityKey(digest)
        check(sig.isNotEmpty()) { "Empty identity signature" }

        // Bech32m token identifier round-trip.
        val rawTokenId = ByteArray(32) { (it + 1).toByte() }
        val encodedToken = encodeBech32mTokenIdentifier(rawTokenId, SparkNetwork.MAINNET)
        val (decodedToken, decodedNetwork) = decodeBech32mTokenIdentifier(encodedToken)
        check(decodedToken.contentEquals(rawTokenId) && decodedNetwork == SparkNetwork.MAINNET) {
            "Token identifier round-trip failed"
        }

        // Protobuf-lite reflection & serialization across spark, common, spark_token, spark_authn.
        val swapReq = Spark.InitiateSwapPrimaryTransferRequest.newBuilder()
            .setAdaptorPublicKeys(
                Spark.AdaptorPublicKeyPackage.newBuilder()
                    .setAdaptorPublicKey(ByteString.copyFrom(ByteArray(33) { 2 }))
                    .setAdaptorV2(true)
                    .build(),
            )
            .build()
        val parsedSwapReq = Spark.InitiateSwapPrimaryTransferRequest.parseFrom(swapReq.toByteArray())
        check(parsedSwapReq.adaptorPublicKeys.adaptorV2) { "Protobuf adaptor_v2 round-trip failed" }

        val commitment = Common.SigningCommitment.newBuilder()
            .setHiding(ByteString.copyFrom(ByteArray(33) { 2 }))
            .setBinding(ByteString.copyFrom(ByteArray(33) { 3 }))
            .build()
        check(Common.SigningCommitment.parseFrom(commitment.toByteArray()).hiding.size() == 33)

        val partialToken = PartialTokenTransaction.newBuilder().setVersion(3).build()
        check(PartialTokenTransaction.parseFrom(partialToken.toByteArray()).version == 3)

        val authChallenge = SparkAuthn.GetChallengeRequest.newBuilder()
            .setPublicKey(ByteString.copyFrom(ByteArray(33) { 2 }))
            .build()
        check(SparkAuthn.GetChallengeRequest.parseFrom(authChallenge.toByteArray()).publicKey.size() == 33)

        // UniFFI + JNA + libspark_frost.so (including adaptor v2 and ECIES).
        val secretKey = randomSecretKeyBytes()
        val publicKey = getPublicKeyBytes(secretKey, true)
        val keyPackage = KeyPackage(secretKey = secretKey, publicKey = publicKey, verifyingKey = publicKey)
        val userNonce = frostNonce(keyPackage)
        val soNonce = frostNonce(keyPackage)
        val soId = "00".repeat(31) + "01"
        val adaptorPub = getPublicKeyBytes(randomSecretKeyBytes(), true)
        val shareV1 = signFrost(
            msg = digest,
            keyPackage = keyPackage,
            nonce = userNonce.nonce,
            selfCommitment = userNonce.commitment,
            statechainCommitments = mapOf(soId to soNonce.commitment),
            adaptorPublicKey = adaptorPub,
            adaptorV2 = false,
        )
        val shareV2 = signFrost(
            msg = digest,
            keyPackage = keyPackage,
            nonce = userNonce.nonce,
            selfCommitment = userNonce.commitment,
            statechainCommitments = mapOf(soId to soNonce.commitment),
            adaptorPublicKey = adaptorPub,
            adaptorV2 = true,
        )
        check(shareV2.size == 32 && !shareV1.contentEquals(shareV2)) { "FROST adaptor v2 share check failed" }

        val plaintext = "spark-r8-ecies".toByteArray()
        val decrypted = decryptEcies(encryptEcies(plaintext, publicKey), secretKey)
        check(decrypted.contentEquals(plaintext)) { "ECIES round-trip failed" }

        // Coroutines + gRPC-OkHttp channel creation + validator guards.
        runBlocking {
            try {
                wallet.start()

                val invalidInvoice = runCatching { wallet.getLightningSendFeeEstimate("not-a-bolt11") }.exceptionOrNull()
                check(invalidInvoice is SparkError.InvalidInvoice) { "Expected InvalidInvoice, got $invalidInvoice" }

                val zeroSend = runCatching { wallet.send(receiverSparkAddress = address, amountSats = 0) }.exceptionOrNull()
                check(zeroSend is SparkError.InvalidArgument) { "Expected InvalidArgument on zero send, got $zeroSend" }

                val zeroWithdraw = runCatching {
                    wallet.withdraw(onChainAddress = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080", amountSats = 0)
                }.exceptionOrNull()
                check(zeroWithdraw is SparkError.InvalidArgument) { "Expected InvalidArgument on zero withdraw, got $zeroWithdraw" }
            } finally {
                wallet.close()
                restored.close()
            }
        }

        return "OK:$address"
    }
}
