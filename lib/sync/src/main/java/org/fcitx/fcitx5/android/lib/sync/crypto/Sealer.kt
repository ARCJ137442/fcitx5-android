/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One direction of an AES-256-GCM stream.
 *
 * Nonces are the sequence number, so no random nonce is ever generated for
 * a message: the key is fresh per session and per direction, and a counter
 * cannot collide with itself. A receiver that has fallen behind or ahead
 * fails the tag check instead of accepting a frame out of order, which is
 * exactly the replay protection the plan asks for.
 *
 * The AAD binds the frame type and the direction label, so a ciphertext
 * cannot be reflected back at its sender as a different message type.
 */
class Sealer(private val key: ByteArray, private val label: String) {

    init {
        require(key.size == 32) { "AES-256-GCM needs a 32-byte key, got ${key.size}" }
    }

    private var counter = 0L

    fun seal(type: Int, payload: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, nonce(counter)),
        )
        cipher.updateAAD(aad(type, counter))
        val sealed = cipher.doFinal(payload)
        counter++
        return sealed
    }

    /**
     * @throws SealedFrameException when the tag does not verify — wrong key,
     *   wrong sequence, wrong type, or a tampered payload.
     */
    fun open(type: Int, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, nonce(counter)),
        )
        cipher.updateAAD(aad(type, counter))
        val plain = try {
            cipher.doFinal(sealed)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw SealedFrameException("frame authentication failed (type $type)", e)
        }
        counter++
        return plain
    }

    /** Exposed for tests: the next nonce this direction would use. */
    internal fun currentCounter(): Long = counter

    private fun nonce(sequence: Long): ByteArray = ByteArray(12).also { out ->
        for (i in 0 until 8) {
            out[4 + i] = (sequence ushr (8 * (7 - i))).toByte()
        }
    }

    private fun aad(type: Int, sequence: Long): ByteArray {
        val prefix = "$AAD_PREFIX|$PROTOCOL_AAD_TAG|$type|$label|$sequence"
        return prefix.toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val AAD_PREFIX = "rime-lan-sync"
        private const val PROTOCOL_AAD_TAG = "v1"
    }
}

class SealedFrameException(message: String, cause: Throwable? = null) : java.io.IOException(
    message, cause
)
