/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HMAC-SHA256 and hex helpers used by the handshake, pairing and tests.
 *
 * Every proof message is a `|`-joined string built from fields that cannot
 * contain `|` (hex, UUID, base64, a device-chosen display name). The display
 * name is the one exception; it is never fed into a proof.
 */
object Proofs {

    private const val MAC = "HmacSHA256"

    fun hmac(key: ByteArray, message: String): String = hex(hmacBytes(key, message))

    fun hmacBytes(key: ByteArray, message: String): ByteArray {
        val mac = Mac.getInstance(MAC)
        mac.init(SecretKeySpec(key, MAC))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8))
    }

    /**
     * Constant-time comparison, so a caller cannot leak a key byte by byte via
     * a timing signal from an early-returning `==`.
     */
    fun verify(key: ByteArray, message: String, expectedHex: String): Boolean {
        val expected = runCatching { hexToBytes(expectedHex) }.getOrNull() ?: return false
        return constantTimeEquals(hmacBytes(key, message), expected)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        if (hex.length % 2 != 0) throw IllegalArgumentException("odd-length hex")
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    /** 32 random bytes, hex encoded: the size used by every key and nonce here. */
    fun randomHex(random: SecureRandom = SecureRandom(), bytes: Int = 32): String =
        hex(ByteArray(bytes).also { random.nextBytes(it) })

    private val HEX = "0123456789abcdef".toCharArray()
}
