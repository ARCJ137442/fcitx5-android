/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.crypto.Hkdf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Official RFC 5869 appendix A vectors for HKDF-SHA256.
 *
 * These are the reason the HKDF is hand-written rather than trusted: a
 * typo in the expand loop still "works" (it produces 32 bytes) but fails
 * these exact byte comparisons.
 */
class HkdfTest {

    private fun hex(value: String): ByteArray {
        val clean = value.filter { !it.isWhitespace() }
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `test case 1 basic`() {
        val ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val prk = Hkdf.extract(salt, ikm)
        assertArrayEquals(
            hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5"),
            prk,
        )
        val okm = Hkdf.expand(prk, info, 42)
        assertArrayEquals(
            hex(
                "3cb25f25faacd57a90434f64d0362f2a" +
                        "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                        "34007208d5b887185865"
            ),
            okm,
        )
    }

    @Test
    fun `test case 2 longer inputs and outputs`() {
        val ikm = hex(
            "000102030405060708090a0b0c0d0e0f" +
                    "101112131415161718191a1b1c1d1e1f" +
                    "202122232425262728292a2b2c2d2e2f" +
                    "303132333435363738393a3b3c3d3e3f" +
                    "404142434445464748494a4b4c4d4e4f"
        )
        val salt = hex(
            "606162636465666768696a6b6c6d6e6f" +
                    "707172737475767778797a7b7c7d7e7f" +
                    "808182838485868788898a8b8c8d8e8f" +
                    "909192939495969798999a9b9c9d9e9f" +
                    "a0a1a2a3a4a5a6a7a8a9aaabacadaeaf"
        )
        val info = hex(
            "b0b1b2b3b4b5b6b7b8b9babbbcbdbebf" +
                    "c0c1c2c3c4c5c6c7c8c9cacbcccdcecf" +
                    "d0d1d2d3d4d5d6d7d8d9dadbdcdddedf" +
                    "e0e1e2e3e4e5e6e7e8e9eaebecedeeef" +
                    "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff"
        )
        val prk = Hkdf.extract(salt, ikm)
        assertArrayEquals(
            hex("06a6b88c5853361a06104c9ceb35b45cef760014904671014a193f40c15fc244"),
            prk,
        )
        val okm = Hkdf.expand(prk, info, 82)
        assertArrayEquals(
            hex(
                "b11e398dc80327a1c8e7f78c596a4934" +
                        "4f012eda2d4efad8a050cc4c19afa97c" +
                        "59045a99cac7827271cb41c65e590e09" +
                        "da3275600c2f09b8367793a9aca3db71" +
                        "cc30c58179ec3e87c14c01d5c1f3434f" +
                        "1d87"
            ),
            okm,
        )
    }

    @Test
    fun `test case 3 zero length salt and info`() {
        val ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val prk = Hkdf.extract(ByteArray(0), ikm)
        assertArrayEquals(
            hex("19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04"),
            prk,
        )
        val okm = Hkdf.expand(prk, ByteArray(0), 42)
        assertArrayEquals(
            hex(
                "8da4e775a563c18f715f802a063c5a31" +
                        "b8a11f5c5ee1879ec3454e5f3c738d2d" +
                        "9d201395faa4b61a96c8"
            ),
            okm,
        )
    }

    @Test
    fun `expand stops exactly at the requested length`() {
        val prk = ByteArray(32) { 7 }
        for (length in intArrayOf(1, 31, 32, 33, 64, 65)) {
            assertEquals(length, Hkdf.expand(prk, ByteArray(0), length).size)
        }
    }

    @Test
    fun `expand rejects zero length and the rfc maximum`() {
        val prk = ByteArray(32) { 1 }
        assertEquals(0, Hkdf.expand(prk, ByteArray(0), 0).size)
        // 255 blocks is the RFC limit; one more block must be refused.
        assertEquals(255 * 32, Hkdf.expand(prk, ByteArray(0), 255 * 32).size)
        try {
            Hkdf.expand(prk, ByteArray(0), 255 * 32 + 1)
            throw AssertionError("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `deriveKey equals extract then expand`() {
        val ikm = ByteArray(16) { it.toByte() }
        val salt = ByteArray(8) { (it + 1).toByte() }
        val info = "info".toByteArray(Charsets.UTF_8)
        assertArrayEquals(
            Hkdf.expand(Hkdf.extract(salt, ikm), info, 48),
            Hkdf.deriveKey(salt, ikm, info, 48),
        )
    }

}
