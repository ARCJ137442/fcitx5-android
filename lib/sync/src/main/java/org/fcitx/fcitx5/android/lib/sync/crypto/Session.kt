/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import org.fcitx.fcitx5.android.lib.sync.scan.Hashing as ScanHashing
import java.security.MessageDigest

/**
 * Derives the per-connection keys and the handshake proofs.
 *
 * Pulled out of the socket code so the exact byte strings can be unit tested:
 * a mismatch here would look like "wrong group key" on a real device and be
 * very hard to tell apart from an actual key mismatch.
 */
object Session {

    const val GROUP_KEY_BYTES = 32
    const val NONCE_BYTES = 32

    /** Direction label used in the AEAD AAD, one per side of the connection. */
    const val LABEL_CLIENT_TO_SERVER = "c2s"
    const val LABEL_SERVER_TO_CLIENT = "s2c"

    /**
     * The two sides of one session, in the order the transcript names them:
     * the connecting device is the client.
     */
    data class Keys(
        val clientToServer: ByteArray,
        val serverToClient: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Keys && clientToServer.contentEquals(other.clientToServer) &&
                    serverToClient.contentEquals(other.serverToClient)

        override fun hashCode(): Int =
            31 * clientToServer.contentHashCode() + serverToClient.contentHashCode()
    }

    /** The proof a peer sends to show it holds the group key. */
    fun authProof(
        groupKey: ByteArray,
        clientId: String,
        serverId: String,
        clientNonce: String,
        serverNonce: String,
    ): String = Proofs.hmac(
        groupKey,
        "${HandshakeText.AUTH}|$clientId|$serverId|$clientNonce|$serverNonce"
    )

    /** The reply proof, built with the roles reversed so it cannot be echoed back. */
    fun authOkProof(
        groupKey: ByteArray,
        clientId: String,
        serverId: String,
        clientNonce: String,
        serverNonce: String,
    ): String = Proofs.hmac(
        groupKey,
        "${HandshakeText.AUTH_OK}|$serverId|$clientId|$serverNonce|$clientNonce"
    )

    fun deriveKeys(
        groupKey: ByteArray,
        clientId: String,
        serverId: String,
        clientNonce: String,
        serverNonce: String,
    ): Keys {
        require(groupKey.size == GROUP_KEY_BYTES) {
            "group key must be $GROUP_KEY_BYTES bytes, got ${groupKey.size}"
        }
        val salt = sha256("$clientNonce|$serverNonce".toByteArray(Charsets.UTF_8))
        val info = "${HandshakeText.SESSION}|$clientId|$serverId".toByteArray(Charsets.UTF_8)
        val material = Hkdf.deriveKey(salt, groupKey, info, GROUP_KEY_BYTES * 2)
        return Keys(
            clientToServer = material.copyOfRange(0, GROUP_KEY_BYTES),
            serverToClient = material.copyOfRange(GROUP_KEY_BYTES, GROUP_KEY_BYTES * 2),
        )
    }

    /**
     * A stable, non-secret handle for the group, so two devices can tell they
     * might belong to the same group before spending a handshake on it. It is
     * a hash, never the group id itself.
     */
    fun groupHandle(groupId: String): String =
        ScanHashing.sha256(groupId.toByteArray(Charsets.UTF_8)).take(8)

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private object HandshakeText {
        const val AUTH = "rime-lan-sync/auth/v1"
        const val AUTH_OK = "rime-lan-sync/auth-ok/v1"
        const val SESSION = "rime-lan-sync/session/v1"
    }
}
