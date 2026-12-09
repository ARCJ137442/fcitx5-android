/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.engine

import org.fcitx.fcitx5.android.lib.sync.crypto.Ecdh
import org.fcitx.fcitx5.android.lib.sync.crypto.Pairing
import org.fcitx.fcitx5.android.lib.sync.crypto.Proofs
import org.fcitx.fcitx5.android.lib.sync.protocol.ControlJson
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameCodec
import org.fcitx.fcitx5.android.lib.sync.protocol.FrameType
import org.fcitx.fcitx5.android.lib.sync.protocol.PairAck
import org.fcitx.fcitx5.android.lib.sync.protocol.PairChallenge
import org.fcitx.fcitx5.android.lib.sync.protocol.PairConfirm
import org.fcitx.fcitx5.android.lib.sync.protocol.PairError
import org.fcitx.fcitx5.android.lib.sync.protocol.PairGrant
import org.fcitx.fcitx5.android.lib.sync.protocol.PairHello
import org.fcitx.fcitx5.android.lib.sync.protocol.ProtocolVersion
import org.fcitx.fcitx5.android.lib.sync.protocol.SecureChannel
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/**
 * Pairing over the same listener the sync rounds use.
 *
 * A joiner connects, shows the six-digit code, and leaves with the group key.
 * The code never travels: both sides derive the same key from an ephemeral
 * ECDH secret plus the code, and each side proves possession of that key
 * before anything secret is handed over.
 *
 * Everything here is unauthenticated until the confirm proof checks out, so a
 * caller that reaches [PairingHost.handle] on an unarmed host is refused
 * rather than helped.
 */
class PairingHost(
    private val groupId: String,
    private val groupKey: ByteArray,
    private val localId: String,
    private val localName: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {

    sealed interface Outcome {
        data class Joined(val deviceId: String, val deviceName: String) : Outcome
        data class Rejected(val code: String, val message: String) : Outcome
    }

    private val lock = Any()
    private var code: Pairing.Code? = null
    private var attempts = 0

    /** True while a code is on screen and not burnt. */
    val isArmed: Boolean get() = synchronized(lock) { code != null }

    val attemptsLeft: Int get() = synchronized(lock) { (Pairing.MAX_ATTEMPTS - attempts).coerceAtLeast(0) }

    /** Starts (or restarts) a pairing window with a fresh code. */
    fun arm(now: Long = clock()): Pairing.Code {
        val fresh = Pairing.generateCode(now, random)
        synchronized(lock) {
            code = fresh
            attempts = 0
        }
        return fresh
    }

    fun disarm() = synchronized(lock) {
        code = null
        attempts = 0
    }

    /**
     * Serves one PAIR_HELLO.
     *
     * The whole exchange happens here, on the caller's thread: it is a handful
     * of round trips and the listener is single-threaded by design.
     */
    fun handle(input: InputStream, output: OutputStream, helloFrame: FrameCodec.Frame): Outcome {
        val channel = SecureChannel(input, output)
        return try {
            exchange(channel, helloFrame)
        } catch (e: Exception) {
            Outcome.Rejected("io", e.message ?: "配对失败")
        } finally {
            channel.close()
        }
    }

    private fun exchange(channel: SecureChannel, helloFrame: FrameCodec.Frame): Outcome {
        val hello = decode<PairHello>(helloFrame.payload)
        if (hello.v != ProtocolVersion.VERSION) {
            return reject(channel, "version", ProtocolVersion.REFUSE_MESSAGE)
        }
        val active = synchronized(lock) {
            when {
                code == null -> null
                code!!.isExpired(clock()) -> {
                    code = null
                    null
                }
                attempts >= Pairing.MAX_ATTEMPTS -> null
                else -> code
            }
        } ?: return reject(channel, "no-pairing", "本机当前没有开启配对，或配对码已过期")

        val peerPublic = runCatching { Proofs.hexToBytes(hello.ephPub) }.getOrNull()
            ?: return reject(channel, "malformed", "配对公钥格式不正确")
        if (peerPublic.isEmpty() || peerPublic.size > Ecdh.MAX_PUBLIC_KEY_BYTES) {
            return reject(channel, "malformed", "配对公钥长度不正确")
        }

        val keyPair = Ecdh.generateKeyPair()
        val myNonce = Proofs.randomHex(random, bytes = 16)
        channel.sendJson(
            FrameType.PAIR_CHALLENGE,
            PairChallenge(
                did = localId,
                ephPub = Proofs.hex(Ecdh.encodePublicKey(keyPair.public)),
                nonce = myNonce,
            ),
        )

        val confirmFrame = channel.receive()
            ?: return Outcome.Rejected("io", "对端在配对中途断开")
        if (confirmFrame.type == FrameType.PAIR_ERROR) {
            return Outcome.Rejected("peer", decode<PairError>(confirmFrame.payload).message)
        }
        if (confirmFrame.type != FrameType.PAIR_CONFIRM) {
            return reject(channel, "unexpected", "配对期间出现意外的帧 ${confirmFrame.type}")
        }
        val confirm = decode<PairConfirm>(confirmFrame.payload)

        val shared = runCatching { Ecdh.sharedSecret(keyPair.private, peerPublic) }.getOrElse {
            return reject(channel, "malformed", "配对公钥无法使用")
        }
        val derived = Pairing.deriveKey(shared, active.value, myNonce, hello.nonce)
        if (!Pairing.verifyConfirm(derived, hello.did, localId, confirm.mac)) {
            val left = synchronized(lock) {
                attempts++
                if (attempts >= Pairing.MAX_ATTEMPTS) code = null
                Pairing.MAX_ATTEMPTS - attempts
            }
            return if (left <= 0) {
                reject(channel, "too-many", "配对码错误次数过多，请重新生成")
            } else {
                reject(channel, "bad-code", "配对码不正确，还可以再试 $left 次")
            }
        }

        val grantNonce = ByteArray(12).also { random.nextBytes(it) }
        val sealed = Pairing.sealGrant(derived, groupId, localId, groupKey, grantNonce)
        channel.sendJson(
            FrameType.PAIR_GRANT,
            PairGrant(nonce = Proofs.hex(grantNonce), ciphertext = Proofs.hex(sealed)),
        )

        // The joiner confirms last: a joiner that rejected the grant (wrong
        // sync id, a group it did not expect) never gets registered here.
        val ackFrame = channel.receive()
        if (ackFrame == null || ackFrame.type != FrameType.PAIR_ACK) {
            return Outcome.Rejected("no-ack", "对端未确认收到同步密钥")
        }
        val ack = decode<PairAck>(ackFrame.payload)
        if (!Pairing.verifyGrant(derived, hello.did, localId, ack.mac)) {
            return Outcome.Rejected("bad-ack", "对端未证明它已收到同步密钥")
        }
        return Outcome.Joined(hello.did, hello.deviceName)
    }

    private fun reject(channel: SecureChannel, code: String, message: String): Outcome {
        runCatching { channel.sendJson(FrameType.PAIR_ERROR, PairError(code, message)) }
        return Outcome.Rejected(code, message)
    }

    private inline fun <reified T> decode(payload: ByteArray): T =
        ControlJson.decodeFromString(payload.toString(Charsets.UTF_8))
}

/**
 * Joiner side of pairing: connect, prove the code, receive the group key.
 *
 * @param granterId from discovery, or null when the address came from manual
 *   entry. A null value just leaves the identity check to the sealed grant.
 * @throws IOException when the code is wrong, the window closed, or the peer
 *   did not answer.
 */
fun runPairingClient(
    host: String,
    port: Int,
    localId: String,
    localName: String,
    expectedGroupId: String,
    code: String,
    random: SecureRandom = SecureRandom(),
    cancellation: RoundCancellation? = null,
): Pairing.Grant {
    val socket = Socket()
    try {
        cancellation?.attach(socket)
        socket.use {
        SyncNet.configure(socket, SyncNet.TRANSFER_TIMEOUT_MS)
        socket.connect(InetSocketAddress(host, port), SyncNet.CONNECT_TIMEOUT_MS)
        val channel = SecureChannel(socket.getInputStream(), socket.getOutputStream())
        try {
            return pair(channel, localId, localName, expectedGroupId, code, random)
        } finally {
            runCatching { channel.send(FrameType.BYE, ByteArray(0)) }
            runCatching { channel.close() }
        }
        }
    } finally {
        cancellation?.detach(socket)
        runCatching { socket.close() }
    }
}

private fun pair(
    channel: SecureChannel,
    localId: String,
    localName: String,
    expectedGroupId: String,
    code: String,
    random: SecureRandom,
): Pairing.Grant {
    val keyPair = Ecdh.generateKeyPair()
    val myNonce = Proofs.randomHex(random, bytes = 16)
    channel.sendJson(
        FrameType.PAIR_HELLO,
        PairHello(
            did = localId,
            deviceName = localName,
            ephPub = Proofs.hex(Ecdh.encodePublicKey(keyPair.public)),
            nonce = myNonce,
        ),
    )

    val reply = channel.receive() ?: throw IOException("对方没有回应配对请求")
    if (reply.type == FrameType.PAIR_ERROR) {
        throw IOException(decode<PairError>(reply.payload).message)
    }
    if (reply.type != FrameType.PAIR_CHALLENGE) {
        throw IOException("配对时收到意外的帧 ${reply.type}")
    }
    val challenge = decode<PairChallenge>(reply.payload)
    val peerPublic = runCatching { Proofs.hexToBytes(challenge.ephPub) }.getOrNull()
        ?: throw IOException("对方的配对公钥格式不正确")
    if (peerPublic.isEmpty() || peerPublic.size > Ecdh.MAX_PUBLIC_KEY_BYTES) {
        throw IOException("对方的配对公钥长度不正确")
    }
    val shared = runCatching { Ecdh.sharedSecret(keyPair.private, peerPublic) }
        .getOrElse { throw IOException("对方的配对公钥无法使用") }
    val derived = Pairing.deriveKey(shared, code, challenge.nonce, myNonce)
    channel.sendJson(
        FrameType.PAIR_CONFIRM,
        PairConfirm(Pairing.confirmProof(derived, localId, challenge.did)),
    )

    val result = channel.receive() ?: throw IOException("对方没有下发同步密钥")
    if (result.type == FrameType.PAIR_ERROR) {
        throw IOException(decode<PairError>(result.payload).message)
    }
    if (result.type != FrameType.PAIR_GRANT) {
        throw IOException("配对时收到意外的帧 ${result.type}")
    }
    val grantFrame = decode<PairGrant>(result.payload)
    val nonce = runCatching { Proofs.hexToBytes(grantFrame.nonce) }.getOrNull()
        ?: throw IOException("同步密钥的随机数格式不正确")
    val ciphertext = runCatching { Proofs.hexToBytes(grantFrame.ciphertext) }.getOrNull()
        ?: throw IOException("同步密钥的密文格式不正确")
    val grant = Pairing.openGrant(derived, expectedGroupId, nonce, ciphertext)
        ?: throw IOException("无法解开同步密钥：配对码、同步 ID 或设备不匹配")
    if (grant.granterId != challenge.did) {
        throw IOException("配对过程中对方更换了设备身份")
    }
    channel.sendJson(
        FrameType.PAIR_ACK,
        PairAck(did = localId, mac = Pairing.grantProof(derived, localId, challenge.did)),
    )
    return grant
}

private inline fun <reified T> decode(payload: ByteArray): T =
    ControlJson.decodeFromString(payload.toString(Charsets.UTF_8))
