package dev.quickapk.receiver

import dev.quickapk.receiver.ProtoReader.firstBytes
import dev.quickapk.receiver.ProtoReader.firstVarint
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Implements Google's UKEY2 (P256_SHA512) key exchange and SecureMessage
 * (AES-256-CBC + HMAC-SHA256) channel used by Android Quick Share.
 */
class QuickShareCrypto {
    private val random = SecureRandom()
    private val keyPair: KeyPair

    private lateinit var decryptKey: ByteArray
    private lateinit var verifyKey: ByteArray
    private lateinit var encryptKey: ByteArray
    private lateinit var signKey: ByteArray

    var authPin: String = "0000"
        private set

    private var sendSeq = 0
    private var recvSeq = 0

    init {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), random)
        keyPair = kpg.generateKeyPair()
    }

    fun buildServerInitMessage(): ByteArray {
        val pub = keyPair.public as ECPublicKey
        val genericPubKey = ProtoWriter().apply {
            writeInt32(1, 1) // EC_P256
            writeMessage(2) {
                writeBytes(1, pub.w.affineX.toByteArray())
                writeBytes(2, pub.w.affineY.toByteArray())
            }
        }.toByteArray()

        val randBytes = ByteArray(32).also { random.nextBytes(it) }
        val serverInit = ProtoWriter().apply {
            writeInt32(1, 1) // version = 1
            writeBytes(2, randBytes)
            writeInt32(3, 200) // P256_SHA512
            writeBytes(4, genericPubKey)
        }.toByteArray()

        return ProtoWriter().apply {
            writeInt32(1, 3) // SERVER_INIT
            writeBytes(2, serverInit)
        }.toByteArray()
    }

    fun completeHandshake(
        clientInitRaw: ByteArray,
        serverInitRaw: ByteArray,
        clientFinishRaw: ByteArray,
        expectedCommitment: ByteArray?,
    ) {
        if (expectedCommitment != null) {
            val digest = MessageDigest.getInstance("SHA-512").digest(clientFinishRaw)
            if (!MessageDigest.isEqual(digest, expectedCommitment)) {
                error("UKEY2 commitment mismatch")
            }
        }

        val outerFields = ProtoReader.parse(clientFinishRaw)
        val msgType = outerFields.firstVarint(1)?.toInt()
        if (msgType != 4) error("Expected UKEY2 CLIENT_FINISH, got $msgType")

        val finishData = outerFields.firstBytes(2) ?: error("Missing CLIENT_FINISH payload")
        val finishFields = ProtoReader.parse(finishData)
        val genericKeyBytes = finishFields.firstBytes(1) ?: error("Missing client public_key")
        val genericFields = ProtoReader.parse(genericKeyBytes)
        val ecKeyBytes = genericFields.firstBytes(2) ?: error("Missing ec_p256_public_key")
        val ecFields = ProtoReader.parse(ecKeyBytes)
        val xBytes = ecFields.firstBytes(1) ?: error("Missing EC X coordinate")
        val yBytes = ecFields.firstBytes(2) ?: error("Missing EC Y coordinate")

        val serverPub = keyPair.public as ECPublicKey
        val clientPoint = ECPoint(BigInteger(1, xBytes), BigInteger(1, yBytes))
        val clientPubSpec = ECPublicKeySpec(clientPoint, serverPub.params)
        val clientPublicKey = KeyFactory.getInstance("EC").generatePublic(clientPubSpec)

        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(clientPublicKey, true)
        val rawSharedSecret = agreement.generateSecret()

        // UKEY2 hashes the raw ECDH secret with SHA-256 before HKDF
        val dhs = sha256(rawSharedSecret)
        val info = clientInitRaw + serverInitRaw

        val authBytes = hkdfSha256(dhs, "UKEY2 v1 auth".toByteArray(StandardCharsets.UTF_8), info, 32)
        authPin = deriveFourDigitPin(authBytes)

        val nextSecret = hkdfSha256(dhs, "UKEY2 v1 next".toByteArray(StandardCharsets.UTF_8), info, 32)
        val d2dSalt = sha256("D2D".toByteArray(StandardCharsets.UTF_8))
        val clientKey = hkdfSha256(nextSecret, d2dSalt, "client".toByteArray(StandardCharsets.UTF_8), 32)
        val serverKey = hkdfSha256(nextSecret, d2dSalt, "server".toByteArray(StandardCharsets.UTF_8), 32)

        val smSalt = sha256("SecureMessage".toByteArray(StandardCharsets.UTF_8))
        val encInfo = "ENC:2".toByteArray(StandardCharsets.UTF_8)
        val sigInfo = "SIG:1".toByteArray(StandardCharsets.UTF_8)

        decryptKey = hkdfSha256(clientKey, smSalt, encInfo, 32)
        verifyKey = hkdfSha256(clientKey, smSalt, sigInfo, 32)
        encryptKey = hkdfSha256(serverKey, smSalt, encInfo, 32)
        signKey = hkdfSha256(serverKey, smSalt, sigInfo, 32)
    }

    fun encryptFrame(plainOfflineFrame: ByteArray): ByteArray {
        sendSeq += 1
        val d2dMsg = ProtoWriter().apply {
            writeBytes(1, plainOfflineFrame)
            writeInt32(2, sendSeq)
        }.toByteArray()

        val iv = ByteArray(16).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryptKey, "AES"), IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(d2dMsg)

        val gcmMetadata = ProtoWriter().apply {
            writeInt32(1, 6) // DEVICE_TO_DEVICE_MESSAGE
            writeInt32(2, 1) // version = 1
        }.toByteArray()

        val headerAndBody = ProtoWriter().apply {
            writeMessage(1) {
                writeInt32(1, 1) // HMAC_SHA256
                writeInt32(2, 2) // AES_256_CBC
                writeBytes(5, iv)
                writeBytes(6, gcmMetadata)
            }
            writeBytes(2, ciphertext)
        }.toByteArray()

        val sig = hmacSha256(signKey, headerAndBody)
        return ProtoWriter().apply {
            writeBytes(1, headerAndBody)
            writeBytes(2, sig)
        }.toByteArray()
    }

    fun decryptFrame(secureMessageBytes: ByteArray): ByteArray {
        val smFields = ProtoReader.parse(secureMessageBytes)
        val headerAndBody = smFields.firstBytes(1) ?: error("Missing SecureMessage header_and_body")
        val signature = smFields.firstBytes(2) ?: error("Missing SecureMessage signature")

        val expectedSig = hmacSha256(verifyKey, headerAndBody)
        if (!MessageDigest.isEqual(expectedSig, signature)) {
            error("SecureMessage HMAC verification failed")
        }

        val habFields = ProtoReader.parse(headerAndBody)
        val headerBytes = habFields.firstBytes(1) ?: error("Missing SecureMessage header")
        val bodyBytes = habFields.firstBytes(2) ?: error("Missing SecureMessage body")
        val iv = ProtoReader.parse(headerBytes).firstBytes(5) ?: error("Missing AES IV")

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(decryptKey, "AES"), IvParameterSpec(iv))
        val plainD2d = cipher.doFinal(bodyBytes)

        val d2dFields = ProtoReader.parse(plainD2d)
        val seq = d2dFields.firstVarint(2)?.toInt()
        if (seq != null) {
            recvSeq = seq
        }
        return d2dFields.firstBytes(1) ?: error("Missing DeviceToDeviceMessage payload")
    }

    private fun deriveFourDigitPin(authBytes: ByteArray): String {
        var hash = 0
        var multiplier = 1
        val mod = 9973
        for (i in 0 until minOf(5, authBytes.size)) {
            val signed = authBytes[i].toInt()
            hash = (hash + signed * multiplier) % mod
            multiplier = (multiplier * 31) % mod
        }
        val positive = Math.abs(hash) % 10000
        return String.format(Locale.US, "%04d", positive)
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter += 1
        }
        return out
    }
}
