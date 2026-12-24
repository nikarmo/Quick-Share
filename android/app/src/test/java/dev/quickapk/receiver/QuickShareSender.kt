package dev.quickapk.receiver

import dev.quickapk.receiver.ProtoReader.firstBytes
import dev.quickapk.receiver.ProtoReader.firstVarint
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The phone's side of Quick Share, enough to offer and send files to [QuickShareEmulator]. */
class QuickShareSender(port: Int) : Closeable {
    private val socket = Socket("127.0.0.1", port).apply { soTimeout = 15_000 }
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())
    private val clientKey: ByteArray
    private val serverKey: ByteArray
    private var seq = 0
    private var nextPayloadId = 1L

    var keepAlives = 0
        private set

    init {
        val name = "Test Phone".toByteArray()
        write(proto {
            writeInt32(1, 1)
            writeMessage(2) {
                writeInt32(1, 1)
                writeMessage(2) { writeBytes(6, ByteArray(17) + name.size.toByte() + name) }
            }
        })

        val keys = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val public = keys.public as ECPublicKey
        val finish = proto {
            writeInt32(1, 4)
            writeMessage(2) {
                writeMessage(1) {
                    writeInt32(1, 1)
                    writeMessage(2) {
                        writeBytes(1, public.w.affineX.toByteArray())
                        writeBytes(2, public.w.affineY.toByteArray())
                    }
                }
            }
        }
        val init = proto {
            writeInt32(1, 2)
            writeMessage(2) {
                writeInt32(1, 1)
                writeBytes(2, ByteArray(32))
                writeMessage(3) {
                    writeInt32(1, 200)
                    writeBytes(2, MessageDigest.getInstance("SHA-512").digest(finish))
                }
            }
        }
        write(init)
        val serverInit = read()
        write(finish)

        val point = serverInit.sub(2).sub(4).sub(2)
        val serverPublic = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(
                ECPoint(BigInteger(1, point.sub(1)), BigInteger(1, point.sub(2))),
                public.params
            )
        )
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(keys.private)
            doPhase(serverPublic, true)
            sha256(generateSecret())
        }
        val next = hkdf(secret, "UKEY2 v1 next".toByteArray(), init + serverInit)
        val salt = sha256("D2D".toByteArray())
        clientKey = hkdf(next, salt, "client".toByteArray())
        serverKey = hkdf(next, salt, "server".toByteArray())

        write(proto { writeInt32(1, 1); writeMessage(2) { writeInt32(1, 2) } })
        read() // the receiver's CONNECTION_RESPONSE
    }

    fun offer(payloadId: Long, fileName: String, size: Int) = sendPayload(nextPayloadId++, 1, size, proto {
        writeInt32(1, 1)
        writeMessage(2) {
            writeInt32(1, 1) // INTRODUCTION
            writeMessage(2) {
                writeMessage(1) {
                    writeString(1, fileName)
                    writeVarint(3, payloadId)
                    writeVarint(4, size.toLong())
                }
            }
        }
    })

    fun sendFile(payloadId: Long, announcedSize: Int, body: ByteArray) =
        sendPayload(payloadId, 2, announcedSize, body)

    /** Reads until the receiver answers the offer; returns its status (1 accept, 2 reject). */
    fun awaitAnswer(): Int {
        while (true) {
            val v1 = decrypt(read()).sub(2)
            when (v1.int(1)) {
                5 -> keepAlives++
                3 -> {
                    val body = v1.sub(4).sub(3).let { ProtoReader.parse(it).firstBytes(3) }
                    if (body == null || body.isEmpty()) continue
                    val frame = body.sub(2)
                    if (frame.int(1) == 2) return frame.sub(3).int(1)
                }
            }
        }
    }

    override fun close() = socket.close()

    private fun sendPayload(id: Long, type: Int, size: Int, body: ByteArray) {
        for (last in listOf(false, true)) {
            encryptAndWrite(proto {
                writeInt32(1, 1)
                writeMessage(2) {
                    writeInt32(1, 3)
                    writeMessage(4) {
                        writeInt32(1, 1)
                        writeMessage(2) { writeVarint(1, id); writeInt32(2, type); writeVarint(3, size.toLong()) }
                        writeMessage(3) {
                            writeInt32(1, if (last) 1 else 0)
                            writeBytes(3, if (last) ByteArray(0) else body)
                        }
                    }
                }
            })
        }
    }

    private fun encryptAndWrite(frame: ByteArray) {
        val iv = ByteArray(16)
        val message = proto { writeBytes(1, frame); writeInt32(2, ++seq) }
        val headerAndBody = proto {
            writeMessage(1) { writeBytes(5, iv) }
            writeBytes(2, aes(Cipher.ENCRYPT_MODE, clientKey, iv, message))
        }
        write(proto {
            writeBytes(1, headerAndBody)
            writeBytes(2, hmac(secureKey(clientKey, "SIG:1"), headerAndBody))
        })
    }

    private fun decrypt(secure: ByteArray): ByteArray {
        val headerAndBody = secure.sub(1)
        val iv = headerAndBody.sub(1).sub(5)
        return aes(Cipher.DECRYPT_MODE, serverKey, iv, headerAndBody.sub(2)).sub(1)
    }

    private fun aes(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray) =
        Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(mode, SecretKeySpec(secureKey(key, "ENC:2"), "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    private fun secureKey(key: ByteArray, purpose: String) =
        hkdf(key, sha256("SecureMessage".toByteArray()), purpose.toByteArray())

    private fun write(data: ByteArray) {
        output.writeInt(data.size)
        output.write(data)
        output.flush()
    }

    private fun read() = ByteArray(input.readInt()).also { input.readFully(it) }

    private fun proto(block: ProtoWriter.() -> Unit) = ProtoWriter().apply(block).toByteArray()
    private fun ByteArray.sub(field: Int) = ProtoReader.parse(this).firstBytes(field)!!
    private fun ByteArray.int(field: Int) = ProtoReader.parse(this).firstVarint(field)!!.toInt()

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    private fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray) =
        hmac(hmac(salt, ikm), info + 1.toByte())
}
