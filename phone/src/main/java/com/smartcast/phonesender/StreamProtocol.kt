package com.smartcast.phonesender

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Shared framed binary TCP protocol (big-endian via DataInputStream/DataOutputStream).
 * Must match com.smartcast.tvreceiver.cast.StreamProtocol byte-for-byte.
 *
 * Frame header (10 bytes):
 *   - magic:         4 bytes int  (0x53435456 = "SCTV")
 *   - version:       1 byte       (0x01)
 *   - packetType:    1 byte
 *   - payloadLength: 4 bytes int  (0..MAX_PAYLOAD_BYTES)
 */
object StreamProtocol {
    const val MAGIC: Int = 0x53435456
    const val VERSION: Byte = 1
    const val DEFAULT_PORT: Int = 8888
    const val MAX_PAYLOAD_BYTES: Int = 8 * 1024 * 1024

    const val TYPE_AUTH: Byte = 0x01
    const val TYPE_AUTH_OK: Byte = 0x02
    const val TYPE_AUTH_ERR: Byte = 0x03
    const val TYPE_METADATA: Byte = 0x04
    const val TYPE_H264_CONFIG: Byte = 0x05
    const val TYPE_H264_FRAME: Byte = 0x06
    const val TYPE_STOP: Byte = 0x07
    const val TYPE_PING: Byte = 0x08
    const val TYPE_PONG: Byte = 0x09

    data class Packet(val type: Byte, val payload: ByteArray)

    @Throws(IOException::class)
    fun writePacket(out: DataOutputStream, type: Byte, payload: ByteArray = EMPTY_BYTES) {
        synchronized(out) {
            out.writeInt(MAGIC)
            out.writeByte(VERSION.toInt())
            out.writeByte(type.toInt())
            out.writeInt(payload.size)
            if (payload.isNotEmpty()) {
                out.write(payload)
            }
            out.flush()
        }
    }

    @Throws(IOException::class)
    fun readPacket(input: DataInputStream): Packet {
        val magic = input.readInt()
        if (magic != MAGIC) {
            throw IOException("Invalid stream magic: 0x${magic.toString(16)}")
        }
        val version = input.readByte()
        if (version != VERSION) {
            throw IOException("Unsupported protocol version: $version")
        }
        val type = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > MAX_PAYLOAD_BYTES) {
            throw IOException("Invalid payload length: $length")
        }
        val payload = ByteArray(length)
        if (length > 0) {
            input.readFully(payload)
        }
        return Packet(type, payload)
    }

    fun buildMetadataPayload(width: Int, height: Int, rotationDegrees: Int, isPortrait: Boolean): ByteArray {
        val baos = ByteArrayOutputStream(13)
        DataOutputStream(baos).use { dos ->
            dos.writeInt(width)
            dos.writeInt(height)
            dos.writeInt(rotationDegrees)
            dos.writeByte(if (isPortrait) 1 else 0)
        }
        return baos.toByteArray()
    }

    fun buildFramePayload(ptsUs: Long, flags: Int, nalBytes: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(12 + nalBytes.size)
        DataOutputStream(baos).use { dos ->
            dos.writeLong(ptsUs)
            dos.writeInt(flags)
            dos.write(nalBytes)
        }
        return baos.toByteArray()
    }

    val EMPTY_BYTES = ByteArray(0)
}
