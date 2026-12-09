/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The code-derived key both sides build during pairing.
 *
 * Security rests entirely on the six-digit code: everything else on the wire
 * is public. Three attempts, two minutes, and a per-pairing ECDH secret mean
 * an eavesdropper cannot brute force the code offline, because the salt
 * includes nonces they would have to bind to an actual handshake.
 */
object Pairing {

    /** Attempts before the code is burned and a new one must be generated. */
    const val MAX_ATTEMPTS = 3

    /** How long a generated code stays valid. */
    const val CODE_TTL_MS = 120_000L

    const val GROUP_KEY_BYTES = 32

    private const val INFO = "rime-lan-sync/pair/v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    data class Code(val value: String, val issuedAt: Long) {
        init {
            require(value.length == 6 && value.all { it in '0'..'9' }) {
                "pairing code must be 6 digits: $value"
            }
        }

        fun isExpired(now: Long): Boolean = now - issuedAt > CODE_TTL_MS
    }

    fun generateCode(now: Long, random: SecureRandom = SecureRandom()): Code {
        val value = (0 until 6).map { random.nextInt(10) }.joinToString("")
        return Code(value, now)
    }

    /**
     * K = HKDF-SHA256(ECDH_Z, salt = SHA256(code | nonceA | nonceB), info = ...).
     *
     * @param code the six digits the user typed; whitespace is tolerated because
     *   users copy it from the other screen.
     */
    fun deriveKey(
        sharedSecret: ByteArray,
        code: String,
        nonceA: String,
        nonceB: String,
    ): ByteArray {
        val normalized = code.filter { it in '0'..'9' }
        require(normalized.length == 6) { "pairing code must be 6 digits" }
        val salt = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$normalized|$nonceA|$nonceB".toByteArray(Charsets.UTF_8))
        return Hkdf.deriveKey(salt, sharedSecret, INFO.toByteArray(Charsets.UTF_8), GROUP_KEY_BYTES)
    }

    /** Proves the sender knows [key]; the text differs per direction. */
    fun confirmProof(key: ByteArray, joinerId: String, granterId: String): String =
        Proofs.hmac(key, "rime-lan-sync/pair-confirm/v1|$joinerId|$granterId")

    /** Proves the granter holds [key] too, and lets the joiner verify the grant. */
    fun grantProof(key: ByteArray, joinerId: String, granterId: String): String =
        Proofs.hmac(key, "rime-lan-sync/pair-grant/v1|$granterId|$joinerId")

    /** Constant-time check of a [confirmProof] sent by a joiner. */
    fun verifyConfirm(key: ByteArray, joinerId: String, granterId: String, mac: String): Boolean =
        Proofs.verify(key, "rime-lan-sync/pair-confirm/v1|$joinerId|$granterId", mac)

    /** Constant-time check of a [grantProof] sent back by a joiner. */
    fun verifyGrant(key: ByteArray, joinerId: String, granterId: String, mac: String): Boolean =
        Proofs.verify(key, "rime-lan-sync/pair-grant/v1|$granterId|$joinerId", mac)

    /**
     * Encrypts the group key so only a holder of [key] can read it.
     *
     * The payload carries the group id as well: a joiner that typed the wrong
     * id must reject the grant instead of silently joining another group.
     */
    fun sealGrant(
        key: ByteArray,
        groupId: String,
        granterId: String,
        groupKey: ByteArray,
        nonce: ByteArray,
    ): ByteArray {
        require(nonce.size == 12) { "grant nonce must be 12 bytes" }
        require(groupKey.size == GROUP_KEY_BYTES) { "group key must be 32 bytes" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        val payload = "$groupId|$granterId|${Proofs.hex(groupKey)}".toByteArray(Charsets.UTF_8)
        cipher.updateAAD("rime-lan-sync/pair-grant-aad/v1".toByteArray(Charsets.UTF_8))
        return cipher.doFinal(payload)
    }

    /**
     * @return the group id and key, or null when the grant fails to decrypt or
     *   names a different group than the caller expected.
     */
    fun openGrant(
        key: ByteArray,
        expectedGroupId: String,
        nonce: ByteArray,
        sealed: ByteArray,
    ): Grant? {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD("rime-lan-sync/pair-grant-aad/v1".toByteArray(Charsets.UTF_8))
        val plain = try {
            cipher.doFinal(sealed)
        } catch (e: javax.crypto.AEADBadTagException) {
            return null
        } catch (e: IllegalArgumentException) {
            // Thrown for a wrong-sized nonce or tag; treat as a failed grant.
            return null
        }
        val parts = plain.toString(Charsets.UTF_8).split('|')
        if (parts.size != 3) return null
        val groupId = parts[0]
        val granterId = parts[1]
        if (groupId != expectedGroupId) return null
        val groupKey = runCatching { Proofs.hexToBytes(parts[2]) }.getOrNull() ?: return null
        if (groupKey.size != GROUP_KEY_BYTES) return null
        return Grant(groupId, granterId, groupKey)
    }

    data class Grant(
        val groupId: String,
        val granterId: String,
        val groupKey: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Grant && groupId == other.groupId && granterId == other.granterId &&
                    groupKey.contentEquals(other.groupKey)

        override fun hashCode(): Int = 31 * groupId.hashCode() + groupKey.contentHashCode()
    }
}
