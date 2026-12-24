package dev.quickapk.receiver

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Base64
import dev.quickapk.receiver.ProtoReader.allBytes
import dev.quickapk.receiver.ProtoReader.firstBytes
import dev.quickapk.receiver.ProtoReader.firstVarint
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Emulates a Google Quick Share / Nearby Share Wi-Fi LAN receiver (_FC9F5ED42C8A._tcp.)
 * without requiring Google Play Services on the Android car head unit.
 */
class QuickShareEmulator(
    private val context: Context,
    private val deviceName: String = "Car Radio",
    private val onStatus: (String) -> Unit,
    private val onFileReceived: (SavedApk) -> Unit,
    /** Blocks until the user decides; must call the given function regularly while waiting. */
    private val requestApproval: (IncomingRequest, keepAlive: () -> Unit) -> Boolean,
) {
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private val random = SecureRandom()

    private var serverSocket: ServerSocket? = null
    /** Port the receiver listens on, or null while it is stopped. */
    val port: Int? get() = serverSocket?.localPort

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val endpointId: String = buildString {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        repeat(4) { append(chars[random.nextInt(chars.length)]) }
    }

    fun start() {
        if (running.getAndSet(true)) return

        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("quickapk-quickshare-mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val socket = ServerSocket(0)
        serverSocket = socket
        val boundPort = socket.localPort

        registerMdnsService(boundPort)

        pool.execute {
            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute { handleSession(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    fun reannounce() {
        val port = serverSocket?.localPort ?: return
        if (!running.get()) return
        runCatching {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        }
        registrationListener = null
        registerMdnsService(port)
    }

    fun stop() {
        running.set(false)
        runCatching {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        }
        registrationListener = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
        multicastLock = null
        pool.shutdownNow()
    }

    private fun registerMdnsService(port: Int) {
        val mgr = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (mgr == null) {
            onStatus("Quick Share emulator: NsdManager unavailable on this firmware.")
            return
        }
        nsdManager = mgr

        // Service name: 10 bytes base64url (0x23 + 4-byte endpointId + 0xFC,0x9F,0x5E + 0x00,0x00)
        val nameBytes = ByteArray(10)
        nameBytes[0] = 0x23
        val epBytes = endpointId.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(epBytes, 0, nameBytes, 1, 4)
        nameBytes[5] = 0xFC.toByte()
        nameBytes[6] = 0x9F.toByte()
        nameBytes[7] = 0x5E.toByte()
        nameBytes[8] = 0x00
        nameBytes[9] = 0x00
        val serviceInstanceName = Base64.encodeToString(
            nameBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        // Endpoint info ("n" TXT record): 1-byte bitfield (deviceType=4 Car) + 16 random bytes + len + UTF-8 name
        val utf8Name = deviceName.toByteArray(StandardCharsets.UTF_8).take(19).toByteArray()
        val endpointInfo = ByteArray(1 + 16 + 1 + utf8Name.size)
        endpointInfo[0] = (4 shl 1).toByte() // Visible, device type 4 = Car
        val dummySalt = ByteArray(16).also { random.nextBytes(it) }
        System.arraycopy(dummySalt, 0, endpointInfo, 1, 16)
        endpointInfo[17] = utf8Name.size.toByte()
        System.arraycopy(utf8Name, 0, endpointInfo, 18, utf8Name.size)

        val nRecord = Base64.encodeToString(
            endpointInfo,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = serviceInstanceName
            serviceType = "_FC9F5ED42C8A._tcp."
            setPort(port)
            setAttribute("n", nRecord)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                onStatus("Quick Share visible as \"$deviceName\" on local Wi-Fi (port $port)")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                onStatus("Quick Share mDNS failed (code $errorCode) — use QR code below.")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            onStatus("Quick Share mDNS blocked by firmware — use QR code below.")
        }
    }

    private data class IncomingFileMeta(
        val name: String,
        val payloadId: Long,
        val size: Long,
        val destFile: File,
        var outStream: FileOutputStream? = null,
        var receivedBytes: Long = 0L,
        var completed: Boolean = false,
    )

    private fun handleSession(socket: Socket) {
        val incomingFiles = mutableMapOf<Long, IncomingFileMeta>()
        val bytesBuffers = mutableMapOf<Long, ByteArrayOutputStream>()

        try {
            socket.use { client ->
                client.soTimeout = 45_000
                val input = DataInputStream(BufferedInputStream(client.getInputStream(), 64 * 1024))
                val output = DataOutputStream(client.getOutputStream())

                onStatus("Quick Share: Phone connecting...")

                // 1. Read unencrypted OfflineFrame (CONNECTION_REQUEST)
                val connReqRaw = readFramed(input) ?: return
                val senderName = parseSenderName(connReqRaw) ?: "Android Phone"

                // 2. Read UKEY2 CLIENT_INIT
                val clientInitRaw = readFramed(input) ?: return
                val commitment = extractP256Commitment(clientInitRaw)

                // 3. Send UKEY2 SERVER_INIT
                val crypto = QuickShareCrypto()
                val serverInitRaw = crypto.buildServerInitMessage()
                writeFramed(output, serverInitRaw)

                // 4. Read UKEY2 CLIENT_FINISH and derive session keys
                val clientFinishRaw = readFramed(input) ?: return
                crypto.completeHandshake(clientInitRaw, serverInitRaw, clientFinishRaw, commitment)

                // 5. Exchange unencrypted Nearby Connections CONNECTION_RESPONSE
                val connResp = ProtoWriter().apply {
                    writeInt32(1, 1) // V1
                    writeMessage(2) {
                        writeInt32(1, 2) // CONNECTION_RESPONSE
                        writeMessage(3) {
                            writeInt32(1, 0) // status = 0 (OK)
                            writeInt32(3, 1) // response = 1 (ACCEPT)
                        }
                    }
                }.toByteArray()
                writeFramed(output, connResp)

                // Read sender's unencrypted CONNECTION_RESPONSE
                readFramed(input) ?: return

                onStatus("Quick Share connected to $senderName (PIN ${crypto.authPin}) — waiting for files...")

                // 6. Encrypted SecureMessage loop
                var nextPayloadId = (random.nextLong() and Long.MAX_VALUE) % 1_000_000_000L + 1000L

                fun sendEncryptedSharingFrame(sharingFrame: ByteArray) {
                    val pid = ++nextPayloadId
                    val dataChunk = ProtoWriter().apply {
                        writeInt32(1, 1)
                        writeMessage(2) {
                            writeInt32(1, 3) // PAYLOAD_TRANSFER
                            writeMessage(4) {
                                writeInt32(1, 1) // DATA
                                writeMessage(2) {
                                    writeVarint(1, pid)
                                    writeInt32(2, 1) // BYTES
                                    writeVarint(3, sharingFrame.size.toLong())
                                }
                                writeMessage(3) {
                                    writeInt32(1, 0) // Data chunk (not LAST_CHUNK)
                                    writeVarint(2, 0L)
                                    writeBytes(3, sharingFrame)
                                }
                            }
                        }
                    }.toByteArray()
                    writeFramed(output, crypto.encryptFrame(dataChunk))

                    // Trailing empty LAST_CHUNK frame required by Google Nearby Connections
                    val endChunk = ProtoWriter().apply {
                        writeInt32(1, 1)
                        writeMessage(2) {
                            writeInt32(1, 3)
                            writeMessage(4) {
                                writeInt32(1, 1)
                                writeMessage(2) {
                                    writeVarint(1, pid)
                                    writeInt32(2, 1)
                                    writeVarint(3, sharingFrame.size.toLong())
                                }
                                writeMessage(3) {
                                    writeInt32(1, 1) // LAST_CHUNK
                                    writeVarint(2, sharingFrame.size.toLong())
                                    writeBytes(3, ByteArray(0))
                                }
                            }
                        }
                    }.toByteArray()
                    writeFramed(output, crypto.encryptFrame(endChunk))
                }

                fun sendKeepAlive(isAck: Boolean) {
                    val frame = ProtoWriter().apply {
                        writeInt32(1, 1)
                        writeMessage(2) {
                            writeInt32(1, 5) // KEEP_ALIVE
                            writeMessage(6) { writeBool(1, isAck) }
                        }
                    }.toByteArray()
                    writeFramed(output, crypto.encryptFrame(frame))
                }

                while (running.get()) {
                    val encBytes = readFramed(input) ?: break
                    val plainOffline = crypto.decryptFrame(encBytes)
                    val offlineFields = ProtoReader.parse(plainOffline)
                    val v1Bytes = offlineFields.firstBytes(2) ?: continue
                    val v1Fields = ProtoReader.parse(v1Bytes)
                    val v1Type = v1Fields.firstVarint(1)?.toInt() ?: continue

                    when (v1Type) {
                        5 -> { // KEEP_ALIVE; acks need no answer
                            val isAck = v1Fields.firstBytes(6)
                                ?.let { ProtoReader.parse(it).firstVarint(1) } == 1L
                            if (!isAck) sendKeepAlive(isAck = true)
                        }
                        6 -> { // DISCONNECTION
                            break
                        }
                        3 -> { // PAYLOAD_TRANSFER
                            val ptBytes = v1Fields.firstBytes(4) ?: continue
                            val ptFields = ProtoReader.parse(ptBytes)
                            val packetType = ptFields.firstVarint(1)?.toInt() ?: 1
                            if (packetType != 1) continue

                            val headerBytes = ptFields.firstBytes(2) ?: continue
                            val chunkBytes = ptFields.firstBytes(3) ?: continue
                            val headerFields = ProtoReader.parse(headerBytes)
                            val chunkFields = ProtoReader.parse(chunkBytes)

                            val payloadId = headerFields.firstVarint(1) ?: continue
                            val payloadType = headerFields.firstVarint(2)?.toInt() ?: 1
                            val flags = chunkFields.firstVarint(1)?.toInt() ?: 0
                            val body = chunkFields.firstBytes(3) ?: ByteArray(0)
                            val isLast = (flags and 1) != 0

                            if (payloadType == 1) {
                                // BYTES payload -> Sharing Frame
                                val buf = bytesBuffers.getOrPut(payloadId) { ByteArrayOutputStream() }
                                if (body.isNotEmpty()) buf.write(body)
                                if (isLast) {
                                    bytesBuffers.remove(payloadId)
                                    val sharingData = buf.toByteArray()
                                    if (sharingData.isNotEmpty()) {
                                        handleSharingFrame(
                                            sharingData = sharingData,
                                            senderName = senderName,
                                            incomingFiles = incomingFiles,
                                            pin = crypto.authPin,
                                            sendFrame = ::sendEncryptedSharingFrame,
                                            sendKeepAlive = { sendKeepAlive(isAck = false) },
                                        )
                                    }
                                }
                            } else if (payloadType == 2) {
                                // FILE payload -> Stream straight to disk
                                val meta = incomingFiles[payloadId] ?: continue
                                if (meta.outStream == null && !meta.completed) {
                                    meta.outStream = FileOutputStream(meta.destFile)
                                }
                                if (body.isNotEmpty()) {
                                    meta.outStream?.write(body)
                                    meta.receivedBytes += body.size
                                    val pct = if (meta.size > 0) {
                                        ((meta.receivedBytes * 100) / meta.size).toInt().coerceIn(0, 100)
                                    } else 100
                                    onStatus("Quick Share receiving ${meta.name} ($pct%)...")
                                }
                                if (isLast && !meta.completed) {
                                    meta.outStream?.flush()
                                    meta.outStream?.close()
                                    meta.outStream = null
                                    if (meta.size > 0 && meta.receivedBytes != meta.size) {
                                        error("${meta.name} arrived incomplete")
                                    }
                                    val saved = ApkStore.commitIncoming(context, meta.destFile)
                                    meta.completed = true
                                    onFileReceived(saved)
                                    onStatus("Quick Share received ${saved.displayName} from $senderName")
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            onStatus("Quick Share session ended: ${e.message ?: "connection closed"}")
        } finally {
            incomingFiles.values.forEach { meta ->
                runCatching { meta.outStream?.close() }
                if (!meta.completed && meta.destFile.exists()) {
                    meta.destFile.delete()
                }
            }
        }
    }

    private fun handleSharingFrame(
        sharingData: ByteArray,
        senderName: String,
        pin: String,
        incomingFiles: MutableMap<Long, IncomingFileMeta>,
        sendFrame: (ByteArray) -> Unit,
        sendKeepAlive: () -> Unit,
    ) {
        val frameFields = ProtoReader.parse(sharingData)
        val v1Bytes = frameFields.firstBytes(2) ?: return
        val v1Fields = ProtoReader.parse(v1Bytes)
        val type = v1Fields.firstVarint(1)?.toInt() ?: return

        when (type) {
            3 -> { // PAIRED_KEY_ENCRYPTION
                val dummySigned = ByteArray(72).also { random.nextBytes(it) }
                val dummyHash = ByteArray(6).also { random.nextBytes(it) }
                val pkeReply = ProtoWriter().apply {
                    writeInt32(1, 1)
                    writeMessage(2) {
                        writeInt32(1, 3) // PAIRED_KEY_ENCRYPTION
                        writeMessage(4) {
                            writeBytes(1, dummySigned)
                            writeBytes(2, dummyHash)
                        }
                    }
                }.toByteArray()
                sendFrame(pkeReply)

                val pkrReply = ProtoWriter().apply {
                    writeInt32(1, 1)
                    writeMessage(2) {
                        writeInt32(1, 4) // PAIRED_KEY_RESULT
                        writeMessage(5) {
                            writeInt32(1, 3) // UNABLE
                        }
                    }
                }.toByteArray()
                sendFrame(pkrReply)
            }
            1 -> { // INTRODUCTION
                val introBytes = v1Fields.firstBytes(2) ?: return
                val introFields = ProtoReader.parse(introBytes)
                val offered = introFields.allBytes(1).mapNotNull { fmBytes ->
                    val fm = ProtoReader.parse(fmBytes)
                    val name = fm.firstBytes(1)?.toString(StandardCharsets.UTF_8) ?: "quickshare.apk"
                    val payloadId = fm.firstVarint(3) ?: return@mapNotNull null
                    Triple(payloadId, name, fm.firstVarint(4) ?: 0L)
                }
                if (offered.isEmpty()) {
                    // Text, links and Wi-Fi credentials are not supported.
                    sendFrame(buildResponseFrame(RESPONSE_UNSUPPORTED))
                    onStatus("Quick Share: $senderName sent something other than a file.")
                    return
                }

                onStatus("Quick Share: $senderName wants to send ${offered.size} file(s) (PIN $pin)")
                val request = IncomingRequest(
                    senderName = senderName,
                    pin = pin,
                    fileNames = offered.map { it.second },
                    totalBytes = offered.sumOf { it.third },
                )
                if (!requestApproval(request, sendKeepAlive)) {
                    sendFrame(buildResponseFrame(RESPONSE_REJECT))
                    onStatus("Quick Share: declined files from $senderName")
                    return
                }

                for ((payloadId, name, size) in offered) {
                    val destFile = ApkStore.createIncomingFile(context, name)
                    incomingFiles[payloadId] = IncomingFileMeta(name, payloadId, size, destFile)
                }
                onStatus("Quick Share: receiving ${offered.size} file(s) from $senderName...")
                sendFrame(buildResponseFrame(RESPONSE_ACCEPT))
            }
        }
    }

    private fun buildResponseFrame(status: Int): ByteArray = ProtoWriter().apply {
        writeInt32(1, 1)
        writeMessage(2) {
            writeInt32(1, 2) // RESPONSE
            writeMessage(3) { writeInt32(1, status) }
        }
    }.toByteArray()

    private fun extractP256Commitment(clientInitRaw: ByteArray): ByteArray? {
        val outer = ProtoReader.parse(clientInitRaw)
        val innerBytes = outer.firstBytes(2) ?: return null
        val inner = ProtoReader.parse(innerBytes)
        for (ccBytes in inner.allBytes(3)) {
            val cc = ProtoReader.parse(ccBytes)
            if (cc.firstVarint(1)?.toInt() == 200) {
                return cc.firstBytes(2)
            }
        }
        return null
    }

    private fun parseSenderName(connReqRaw: ByteArray): String? {
        val v1Bytes = ProtoReader.parse(connReqRaw).firstBytes(2) ?: return null
        val reqBytes = ProtoReader.parse(v1Bytes).firstBytes(2) ?: return null
        val reqFields = ProtoReader.parse(reqBytes)
        val infoBytes = reqFields.firstBytes(6)
        if (infoBytes != null && infoBytes.size > 18) {
            val nameLen = infoBytes[17].toInt() and 0xFF
            if (18 + nameLen <= infoBytes.size && nameLen > 0) {
                return String(infoBytes, 18, nameLen, StandardCharsets.UTF_8)
            }
        }
        return reqFields.firstBytes(2)?.toString(StandardCharsets.UTF_8)?.ifBlank { null }
    }

    private fun readFramed(input: DataInputStream): ByteArray? {
        val len = try {
            input.readInt()
        } catch (_: Exception) {
            return null
        }
        if (len <= 0 || len > 16 * 1024 * 1024) return null
        val buf = ByteArray(len)
        input.readFully(buf)
        return buf
    }

    private fun writeFramed(output: DataOutputStream, data: ByteArray) {
        output.writeInt(data.size)
        output.write(data)
        output.flush()
    }

    private companion object {
        // ConnectionResponseFrame.Status in Google's sharing protocol
        const val RESPONSE_ACCEPT = 1
        const val RESPONSE_REJECT = 2
        const val RESPONSE_UNSUPPORTED = 4
    }
}
