/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.crypto.Ecdh
import org.fcitx.fcitx5.android.lib.sync.crypto.Hkdf
import org.fcitx.fcitx5.android.lib.sync.crypto.Pairing
import org.fcitx.fcitx5.android.lib.sync.crypto.Proofs
import org.fcitx.fcitx5.android.lib.sync.crypto.SealedFrameException
import org.fcitx.fcitx5.android.lib.sync.crypto.Sealer
import org.fcitx.fcitx5.android.lib.sync.crypto.Session
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom

class CryptoTest {

    private val random = SecureRandom()

    private fun key() = ByteArray(32).also { random.nextBytes(it) }

    // ------------------------------------------------------------------ AEAD

    @Test
    fun `sealed frame round trips between the two directions`() {
        val material = Session.deriveKeys(key(), "A", "B", "nonceA", "nonceB")
        val client = Sealer(material.clientToServer, Session.LABEL_CLIENT_TO_SERVER)
        val server = Sealer(material.clientToServer, Session.LABEL_CLIENT_TO_SERVER)
        val payload = "hello 同步".toByteArray(Charsets.UTF_8)
        assertArrayEquals(payload, server.open(42, client.seal(42, payload)))
    }

    @Test
    fun `tampered ciphertext is rejected`() {
        val k = key()
        val sealed = Sealer(k, "c2s").seal(7, "payload".toByteArray())
        sealed[3] = (sealed[3].toInt() xor 0x01).toByte()
        try {
            Sealer(k, "c2s").open(7, sealed)
            fail("expected the tag check to fail")
        } catch (expected: SealedFrameException) {
            // expected
        }
    }

    @Test
    fun `a frame cannot be replayed`() {
        val shared = key()
        val sender = Sealer(shared, "c2s")
        val receiver = Sealer(shared, "c2s")
        val sealed = sender.seal(1, "once".toByteArray())
        assertArrayEquals("once".toByteArray(), receiver.open(1, sealed))
        try {
            receiver.open(1, sealed)
            fail("a replayed frame must not open twice")
        } catch (expected: SealedFrameException) {
            // expected
        }
    }

    @Test
    fun `a frame cannot be relabelled with another type`() {
        val shared = key()
        val sender = Sealer(shared, "c2s")
        val receiver = Sealer(shared, "c2s")
        val sealed = sender.seal(10, "x".toByteArray())
        try {
            receiver.open(11, sealed)
            fail("the type is part of the AAD and must be checked")
        } catch (expected: SealedFrameException) {
            // expected
        }
    }

    @Test
    fun `a frame cannot be reflected into the other direction`() {
        val material = Session.deriveKeys(key(), "A", "B", "n1", "n2")
        val c2s = Sealer(material.clientToServer, Session.LABEL_CLIENT_TO_SERVER)
        val s2c = Sealer(material.serverToClient, Session.LABEL_SERVER_TO_CLIENT)
        val sealed = c2s.seal(5, "x".toByteArray())
        try {
            s2c.open(5, sealed)
            fail("the two directions use different keys")
        } catch (expected: SealedFrameException) {
            // expected
        }
    }

    @Test
    fun `the sequence number changes the ciphertext of identical plaintext`() {
        val sealer = Sealer(key(), "c2s")
        val first = sealer.seal(1, "same".toByteArray())
        val second = sealer.seal(1, "same".toByteArray())
        assertFalse(
            "the nonce is the sequence number, so repeats must differ",
            first.contentEquals(second),
        )
    }

    // ------------------------------------------------------------------ keys

    @Test
    fun `session keys depend on both nonces and both identities`() {
        val group = key()
        val base = Session.deriveKeys(group, "A", "B", "n1", "n2")
        assertFalse(base.clientToServer.contentEquals(base.serverToClient))
        assertNotEquals(
            Proofs.hex(Session.deriveKeys(group, "A", "B", "n1", "n2").clientToServer),
            Proofs.hex(Session.deriveKeys(group, "A", "B", "n1", "nX").clientToServer),
        )
        assertNotEquals(
            Proofs.hex(Session.deriveKeys(group, "A", "B", "n1", "n2").clientToServer),
            Proofs.hex(Session.deriveKeys(group, "A", "C", "n1", "n2").clientToServer),
        )
    }

    @Test
    fun `auth proofs are direction specific`() {
        val group = key()
        val forward = Session.authProof(group, "A", "B", "n1", "n2")
        val backward = Session.authOkProof(group, "A", "B", "n1", "n2")
        assertNotEquals(forward, backward)
        assertTrue(Proofs.verify(group, authMessage("A", "B", "n1", "n2"), forward))
        assertFalse(Proofs.verify(group, authMessage("A", "B", "n1", "n2"), backward))
    }

    @Test
    fun `group handle is a hash not the id`() {
        val handle = Session.groupHandle("RIME-7F3A-2C9B")
        assertEquals(8, handle.length)
        assertFalse(handle.contains("RIME-7F3A-2C9B"))
        assertEquals(handle, Session.groupHandle("RIME-7F3A-2C9B"))
        assertNotEquals(handle, Session.groupHandle("RIME-0000-0000"))
    }

    // --------------------------------------------------------------- pairing

    @Test
    fun `pairing derives the same key on both sides`() {
        val a = Ecdh.generateKeyPair()
        val b = Ecdh.generateKeyPair()
        val za = Ecdh.sharedSecret(a.private, b.public)
        val zb = Ecdh.sharedSecret(b.private, a.public)
        assertArrayEquals(za, zb)
        val ka = Pairing.deriveKey(za, "123456", "nA", "nB")
        val kb = Pairing.deriveKey(zb, "123456", "nA", "nB")
        assertArrayEquals(ka, kb)
        assertEquals(32, ka.size)
    }

    @Test
    fun `a wrong pairing code derives a different key`() {
        val a = Ecdh.generateKeyPair()
        val b = Ecdh.generateKeyPair()
        val z = Ecdh.sharedSecret(a.private, b.public)
        assertFalse(
            Pairing.deriveKey(z, "123456", "nA", "nB")
                .contentEquals(Pairing.deriveKey(z, "123457", "nA", "nB"))
        )
    }

    @Test
    fun `codes are six digits and expire`() {
        val code = Pairing.generateCode(now = 1_000)
        assertEquals(6, code.value.length)
        assertTrue(code.value.all { it in '0'..'9' })
        assertFalse(code.isExpired(1_000))
        assertFalse(code.isExpired(1_000 + Pairing.CODE_TTL_MS))
        assertTrue(code.isExpired(1_000 + Pairing.CODE_TTL_MS + 1))
    }

    @Test
    fun `pairing keys are not derived from a code with the wrong length`() {
        val z = ByteArray(32)
        try {
            Pairing.deriveKey(z, "12345", "nA", "nB")
            fail("a 5-digit code must be refused")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun `a grant opens only for the right key and group`() {
        val k = key()
        val groupKey = key()
        val nonce = ByteArray(12) { it.toByte() }
        val sealed = Pairing.sealGrant(k, "RIME-AAAA-BBBB", "A", groupKey, nonce)
        val grant = Pairing.openGrant(k, "RIME-AAAA-BBBB", nonce, sealed)
        requireNotNull(grant) { "the grant must open" }
        assertEquals("A", grant.granterId)
        assertArrayEquals(groupKey, grant.groupKey)
        assertNull("a different group id must be refused", Pairing.openGrant(k, "OTHER", nonce, sealed))
        assertNull("a wrong key must be refused", Pairing.openGrant(key(), "RIME-AAAA-BBBB", nonce, sealed))
    }

    @Test
    fun `grant proofs differ by direction`() {
        val k = key()
        assertNotEquals(
            Pairing.confirmProof(k, "joiner", "granter"),
            Pairing.grantProof(k, "joiner", "granter"),
        )
    }

    // ------------------------------------------------------------------ util

    @Test
    fun `constant time comparison handles different lengths`() {
        assertTrue(Proofs.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(Proofs.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2)))
        assertFalse(Proofs.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
    }

    @Test
    fun `hkdf output length is exact`() {
        assertEquals(48, Hkdf.deriveKey(ByteArray(0), ByteArray(16), ByteArray(0), 48).size)
    }

    private fun authMessage(
        clientId: String, serverId: String, clientNonce: String, serverNonce: String,
    ) = "rime-lan-sync/auth/v1|$clientId|$serverId|$clientNonce|$serverNonce"
}
