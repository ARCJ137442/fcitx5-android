/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HKDF, RFC 5869, with HMAC-SHA256.
 *
 * Written out instead of pulled from a library because minSdk 23 has no
 * `HKDF` in the platform and the project takes no new crypto dependencies.
 * The implementation follows the RFC formula line by line; the official test
 * vectors are in `HkdfTest`.
 */
object Hkdf {

    private const val HASH_LEN = 32
    private const val HASH_NAME = "HmacSHA256"

    /** RFC 5869 §2.2: extract a pseudorandom key from the input key material. */
    fun extract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance(HASH_NAME)
        // An empty salt is defined as HashLen zero bytes. HMAC with a zero-length
        // key and a HashLen zero key are not the same thing, so materialize it.
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_LEN) else salt
        mac.init(SecretKeySpec(effectiveSalt, HASH_NAME))
        return mac.doFinal(ikm)
    }

    /**
     * RFC 5869 §2.3: expand [prk] to [length] bytes.
     *
     * @throws IllegalArgumentException when [length] exceeds what this hash can
     *   produce (255 blocks), which is the RFC limit and far above any use here.
     */
    fun expand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length >= 0) { "length must not be negative: $length" }
        require(length <= 255 * HASH_LEN) { "length too large: $length" }
        if (length == 0) return ByteArray(0)
        val mac = Mac.getInstance(HASH_NAME)
        mac.init(SecretKeySpec(prk, HASH_NAME))
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.reset()
            if (previous.isNotEmpty()) {
                mac.update(previous)
            }
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val toCopy = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, output, offset, toCopy)
            offset += toCopy
            counter++
        }
        return output
    }

    /** extract-then-expand in one step. */
    fun deriveKey(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int): ByteArray =
        expand(extract(salt, ikm), info, length)
}
