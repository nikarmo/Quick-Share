package dev.quickapk.receiver

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Minimal wire-format Protocol Buffers encoder/decoder used by QuickShareEmulator
 * so the Android project builds cleanly with zero protoc plugin dependencies.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun writeVarint(fieldNumber: Int, value: Long) {
        writeTag(fieldNumber, 0)
        writeRawVarint(value)
    }

    fun writeInt32(fieldNumber: Int, value: Int) {
        writeVarint(fieldNumber, value.toLong())
    }

    fun writeBool(fieldNumber: Int, value: Boolean) {
        writeVarint(fieldNumber, if (value) 1L else 0L)
    }

    fun writeBytes(fieldNumber: Int, value: ByteArray) {
        writeTag(fieldNumber, 2)
        writeRawVarint(value.size.toLong())
        out.write(value)
    }

    fun writeString(fieldNumber: Int, value: String) {
        writeBytes(fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
    }

    fun writeMessage(fieldNumber: Int, block: ProtoWriter.() -> Unit) {
        val child = ProtoWriter()
        child.block()
        writeBytes(fieldNumber, child.toByteArray())
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun writeTag(fieldNumber: Int, wireType: Int) {
        writeRawVarint(((fieldNumber shl 3) or wireType).toLong())
    }

    private fun writeRawVarint(v: Long) {
        var value = v
        while (true) {
            if ((value and 0x7FL.inv()) == 0L) {
                out.write(value.toInt())
                return
            }
            out.write(((value.toInt() and 0x7F) or 0x80))
            value = value ushr 7
        }
    }
}

data class ProtoField(
    val number: Int,
    val wireType: Int,
    val varint: Long = 0L,
    val bytes: ByteArray = ByteArray(0),
) {
    fun asString(): String = String(bytes, StandardCharsets.UTF_8)
}

object ProtoReader {
    fun parse(data: ByteArray): List<ProtoField> {
        val fields = mutableListOf<ProtoField>()
        var pos = 0
        val len = data.size

        fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (pos < len && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }

        while (pos < len) {
            val tag = readVarint() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            if (fieldNumber <= 0) break

            when (wireType) {
                0 -> {
                    val v = readVarint() ?: break
                    fields.add(ProtoField(fieldNumber, wireType, varint = v))
                }
                1 -> {
                    if (pos + 8 > len) break
                    pos += 8
                }
                2 -> {
                    val size = readVarint()?.toInt() ?: break
                    if (size < 0 || pos + size > len) break
                    val slice = data.copyOfRange(pos, pos + size)
                    pos += size
                    fields.add(ProtoField(fieldNumber, wireType, bytes = slice))
                }
                5 -> {
                    if (pos + 4 > len) break
                    pos += 4
                }
                else -> break
            }
        }
        return fields
    }

    fun List<ProtoField>.firstVarint(fieldNumber: Int): Long? =
        firstOrNull { it.number == fieldNumber && it.wireType == 0 }?.varint

    fun List<ProtoField>.firstBytes(fieldNumber: Int): ByteArray? =
        firstOrNull { it.number == fieldNumber && it.wireType == 2 }?.bytes

    fun List<ProtoField>.allBytes(fieldNumber: Int): List<ByteArray> =
        filter { it.number == fieldNumber && it.wireType == 2 }.map { it.bytes }
}
