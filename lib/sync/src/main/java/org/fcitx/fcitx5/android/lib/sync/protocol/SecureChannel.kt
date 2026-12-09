/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.protocol

import org.fcitx.fcitx5.android.lib.sync.crypto.Proofs
import org.fcitx.fcitx5.android.lib.sync.crypto.Sealer
import org.fcitx.fcitx5.android.lib.sync.crypto.Session
import java.io.InputStream
import java.io.OutputStream

/**
 * One authenticated, encrypted connection.
 *
 * Handshake is plaintext by necessity (the session key is derived from the
 * two nonces). After [serverHandshake] or [clientHandshake] succeeds, every
 * frame goes through the directional sealers, and a frame that does not
 * verify aborts the connection.
 *
 * The type byte and direction are authenticated as AAD, so a frame cannot be
 * replayed in the other direction or relabelled as another message.
 */
class SecureChannel(
    private val input: InputStream,
    private val output: OutputStream,
) {

    private var sendSealer: Sealer? = null
    private var receiveSealer: Sealer? = null
    private var peerDeviceId: String? = null
    private var peerDeviceName: String? = null

    val peerId: String get() = peerDeviceId ?: error("handshake not completed")
    val peerName: String get() = peerDeviceName ?: error("handshake not completed")
    val isEstablished: Boolean get() = sendSealer != null

    data class Result(val deviceId: String, val deviceName: String)

    /**
     * Server side: wait for HELLO, answer CHALLENGE, verify AUTH, answer AUTH_OK.
     *
     * @param firstFrame a HELLO already read from the stream. The listener has
     *   to read one frame to tell a sync HELLO from a pairing PAIR_HELLO, and
     *   re-reading it here would hang.
     * @throws HandshakeException when the version differs, the proof fails, or
     *   the peer disconnects mid-handshake.
     */
    fun serverHandshake(
        groupKey: ByteArray,
        localId: String,
        localName: String,
        firstFrame: FrameCodec.Frame? = null,
    ): Result {
        val helloPayload = if (firstFrame != null) {
            if (firstFrame.type != FrameType.HELLO) {
                fail("expected HELLO, got ${firstFrame.type}")
            }
            firstFrame.payload
        } else {
            readPlain(FrameType.HELLO)
        }
        val hello = decode<Hello>(helloPayload)
        requireVersion(hello.v)
        val clientNonce = hello.nonce
        val clientId = hello.did
        if (clientId == localId) {
            fail("不能与自己同步：两端使用了相同的设备 ID")
        }
        val serverNonce = Proofs.randomHex()
        writePlain(FrameType.CHALLENGE, encode(Challenge(did = localId, nonce = serverNonce)))
        val authBody = decode<Auth>(readPlain(FrameType.AUTH))
        if (!Proofs.verify(
                groupKey,
                authMessage(clientId, localId, clientNonce, serverNonce),
                authBody.mac,
            )
        ) {
            // The reason is deliberately vague: a valid proof is not handed
            // back to a peer that failed to produce one.
            writePlain(
                FrameType.AUTH_ERROR,
                encode(AuthError("身份校验失败，同步密钥可能不一致")),
            )
            throw HandshakeException("client proof rejected")
        }
        val keys = Session.deriveKeys(groupKey, clientId, localId, clientNonce, serverNonce)
        peerDeviceId = clientId
        peerDeviceName = hello.deviceName
        // AUTH_OK travels in the clear: the client does not install its session
        // keys until it has verified this frame, and the frame carries its own
        // HMAC proof, so nothing is left unauthenticated.
        write(
            FrameType.AUTH_OK,
            encode(
                AuthOk(
                    did = localId,
                    deviceName = localName,
                    mac = Session.authOkProof(
                        groupKey, clientId, localId, clientNonce, serverNonce
                    ),
                )
            ),
        )
        sendSealer = Sealer(keys.serverToClient, Session.LABEL_SERVER_TO_CLIENT)
        receiveSealer = Sealer(keys.clientToServer, Session.LABEL_CLIENT_TO_SERVER)
        return Result(clientId, hello.deviceName)
    }

    /** Client side: send HELLO, read CHALLENGE, prove, then verify AUTH_OK. */
    fun clientHandshake(
        groupKey: ByteArray,
        localId: String,
        localName: String,
        groupHandle: String,
    ): Result {
        val clientNonce = Proofs.randomHex()
        writePlain(
            FrameType.HELLO,
            encode(
                Hello(
                    did = localId,
                    deviceName = localName,
                    nonce = clientNonce,
                    sid = groupHandle,
                )
            ),
        )
        val challenge = decode<Challenge>(readPlain(FrameType.CHALLENGE))
        requireVersion(challenge.v)
        val serverId = challenge.did
        val serverNonce = challenge.nonce
        writePlain(
            FrameType.AUTH,
            encode(
                Auth(
                    mac = Session.authProof(
                        groupKey, localId, serverId, clientNonce, serverNonce
                    )
                )
            ),
        )
        val reply = readPlainAny()
        if (reply.type == FrameType.AUTH_ERROR) {
            val body = decode<AuthError>(reply.payload)
            throw HandshakeException(body.reason)
        }
        if (reply.type != FrameType.AUTH_OK) {
            throw HandshakeException("unexpected frame ${reply.type} during handshake")
        }
        val ok = decode<AuthOk>(reply.payload)
        if (ok.did != serverId) throw HandshakeException("server changed identity mid-handshake")
        if (!Proofs.verify(
                groupKey,
                authOkMessage(serverId, localId, serverNonce, clientNonce),
                ok.mac,
            )
        ) {
            throw HandshakeException("server proof rejected")
        }
        val keys = Session.deriveKeys(groupKey, localId, serverId, clientNonce, serverNonce)
        sendSealer = Sealer(keys.clientToServer, Session.LABEL_CLIENT_TO_SERVER)
        receiveSealer = Sealer(keys.serverToClient, Session.LABEL_SERVER_TO_CLIENT)
        peerDeviceId = serverId
        peerDeviceName = ok.deviceName
        return Result(serverId, ok.deviceName)
    }

    fun send(type: Int, payload: ByteArray) = write(type, payload)

    /** @return null at a clean end of stream. */
    fun receive(): FrameCodec.Frame? {
        val frame = FrameCodec.read(input) ?: return null
        val sealer = receiveSealer ?: return frame
        return FrameCodec.Frame(frame.type, sealer.open(frame.type, frame.payload))
    }

    inline fun <reified T> sendJson(type: Int, body: T) {
        send(type, ControlJson.encodeToString(body).toByteArray(Charsets.UTF_8))
    }

    fun close() {
        runCatching { output.flush() }
    }

    private fun write(type: Int, payload: ByteArray) {
        val sealer = sendSealer
        val bytes = if (sealer == null) payload else sealer.seal(type, payload)
        output.write(FrameCodec.encode(type, bytes))
        output.flush()
    }

    private fun writePlain(type: Int, payload: ByteArray) = write(type, payload)

    private fun readPlain(expectedType: Int): ByteArray {
        val frame = FrameCodec.read(input) ?: throw HandshakeException("peer closed during handshake")
        if (frame.type != expectedType) {
            throw HandshakeException("expected frame $expectedType, got ${frame.type}")
        }
        return frame.payload
    }

    private fun readPlainAny(): FrameCodec.Frame =
        FrameCodec.read(input) ?: throw HandshakeException("peer closed during handshake")

    private fun requireVersion(version: Int) {
        if (version != ProtocolVersion.VERSION) {
            throw HandshakeException(ProtocolVersion.REFUSE_MESSAGE)
        }
    }

    private fun fail(message: String): Nothing = throw HandshakeException(message)

    private inline fun <reified T> decode(payload: ByteArray): T =
        ControlJson.decodeFromString(payload.toString(Charsets.UTF_8))

    private inline fun <reified T> encode(body: T): ByteArray =
        ControlJson.encodeToString(body).toByteArray(Charsets.UTF_8)

    private fun authMessage(
        clientId: String, serverId: String, clientNonce: String, serverNonce: String,
    ): String = "rime-lan-sync/auth/v1|$clientId|$serverId|$clientNonce|$serverNonce"

    private fun authOkMessage(
        serverId: String, clientId: String, serverNonce: String, clientNonce: String,
    ): String = "rime-lan-sync/auth-ok/v1|$serverId|$clientId|$serverNonce|$clientNonce"

    companion object {
        /** A short, non-secret group handle for the HELLO hint. */
        fun groupHandle(groupId: String): String = Session.groupHandle(groupId)
    }
}

class HandshakeException(message: String, cause: Throwable? = null) :
    java.io.IOException(message, cause)
