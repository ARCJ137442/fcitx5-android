/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.protocol

/**
 * Wire framing: `[4-byte big-endian length][1-byte type][payload]`.
 *
 * The length covers the type byte and the payload, so the largest legal
 * payload is [MAX_FRAME_BYTES] minus one. Everything is untrusted input: a
 * declared length outside the bound is rejected before any buffer is
 * allocated.
 */
object FrameCodec {

    /** 1 MiB, per plan §5.4: control pages stay at or below 512 KiB. */
    const val MAX_FRAME_BYTES = 1_048_576

    const val HEADER_BYTES = 5

    data class Frame(val type: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Frame && type == other.type && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * type + payload.contentHashCode()
    }

    fun encode(type: Int, payload: ByteArray): ByteArray {
        require(type in 0..255) { "frame type out of range: $type" }
        require(payload.size + 1 <= MAX_FRAME_BYTES) { "frame too large: ${payload.size + 1}" }
        val total = HEADER_BYTES + payload.size
        val out = ByteArray(total)
        out[0] = (payload.size + 1).ushr(24).toByte()
        out[1] = (payload.size + 1).ushr(16).toByte()
        out[2] = (payload.size + 1).ushr(8).toByte()
        out[3] = (payload.size + 1).toByte()
        out[4] = type.toByte()
        System.arraycopy(payload, 0, out, HEADER_BYTES, payload.size)
        return out
    }

    /**
     * Reads one frame from [input].
     *
     * @return the frame, or null when the stream ended cleanly before the
     *   first header byte. A truncated frame is an error, not null: a socket
     *   that closes mid-frame is a failed session, not a normal end.
     * @throws FrameFormatException when the declared length is impossible.
     */
    fun read(input: java.io.InputStream): Frame? {
        val header = ByteArray(HEADER_BYTES)
        val first = input.read(header, 0, 1)
        if (first < 0) return null
        var read = 1
        while (read < HEADER_BYTES) {
            val n = input.read(header, read, HEADER_BYTES - read)
            if (n < 0) throw FrameFormatException("truncated header")
            read += n
        }
        val declared = ((header[0].toInt() and 0xff) shl 24) or
                ((header[1].toInt() and 0xff) shl 16) or
                ((header[2].toInt() and 0xff) shl 8) or
                (header[3].toInt() and 0xff)
        if (declared <= 0 || declared > MAX_FRAME_BYTES) {
            throw FrameFormatException("declared frame length out of range: $declared")
        }
        val type = header[4].toInt() and 0xff
        val payload = ByteArray(declared - 1)
        var offset = 0
        while (offset < payload.size) {
            val n = input.read(payload, offset, payload.size - offset)
            if (n < 0) throw FrameFormatException("truncated payload")
            offset += n
        }
        return Frame(type, payload)
    }
}

class FrameFormatException(message: String) : java.io.IOException(message)
