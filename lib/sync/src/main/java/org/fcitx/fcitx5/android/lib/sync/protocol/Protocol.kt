/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.DeviceManifest
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone

object ProtocolVersion {
    const val VERSION = 2
    /** Any other version is refused outright; there is no implicit compatibility. */
    const val REFUSE_MESSAGE = "协议版本不匹配，请把两台设备升级到同一版本"
}

/** Frame type bytes. */
object FrameType {
    // Pairing. HELLO and CHALLENGE are plaintext; CONFIRM proves possession of
    // the code-derived key, GRANT carries the group key sealed under it.
    const val PAIR_HELLO = 1
    const val PAIR_CHALLENGE = 2
    const val PAIR_CONFIRM = 3
    const val PAIR_GRANT = 4
    const val PAIR_ACK = 5
    const val PAIR_ERROR = 6

    // Session handshake. These four are plaintext: the session key is not
    // derived until both nonces are on the table.
    const val HELLO = 20
    const val CHALLENGE = 21
    const val AUTH = 22
    const val AUTH_OK = 23
    const val AUTH_ERROR = 24

    // Everything below is sealed with the session keys.
    const val MANIFEST_REQ = 30
    const val MANIFEST = 31

    const val PLAN = 40
    const val PLAN_ACK = 41
    const val STALE = 42
    const val SOURCE_CHANGED = 43

    const val FILE_REQ = 50
    const val FILE_META = 51
    const val FILE_CHUNK = 52
    const val FILE_DONE = 53
    const val FILE_ERROR = 54

    const val DELETE_REQ = 55
    const val DELETE_RESULT = 56
    const val FILE_ACK = 57
    const val FILE_READY = 58

    const val DEPLOY_STATUS = 62

    const val DONE = 70
    const val DONE_ACK = 73
    const val DONE_COMMIT_ACK = 74
    const val ERROR = 71
    const val BYE = 72
}

@Serializable
data class Hello(
    val v: Int = ProtocolVersion.VERSION,
    val did: String,
    val deviceName: String,
    val nonce: String,
    /** sha256(groupId) prefix; a hint for the UI only, never the group id itself. */
    val sid: String,
)

@Serializable
data class Challenge(
    val v: Int = ProtocolVersion.VERSION,
    val did: String,
    val nonce: String,
)

@Serializable
data class Auth(
    val mac: String,
)

@Serializable
data class AuthOk(
    val did: String,
    val deviceName: String,
    /** The server's own proof, so the client authenticates it in return. */
    val mac: String,
)

@Serializable
data class AuthError(
    val reason: String,
)

@Serializable
data class PairHello(
    val v: Int = ProtocolVersion.VERSION,
    val did: String,
    val deviceName: String,
    val ephPub: String,
    val nonce: String,
)

/**
 * [did] is the granter's own device id: the joiner needs it to build the
 * confirm proof, and manual `host:port` pairing has no discovery record to
 * read it from. It is verified afterwards against the sealed grant.
 */
@Serializable
data class PairChallenge(
    val did: String,
    val ephPub: String,
    val nonce: String,
)

@Serializable
data class PairConfirm(
    val mac: String,
)

/** AES-GCM(K) over `groupId | grantingDeviceId | groupKey`. */
@Serializable
data class PairGrant(
    val nonce: String,
    val ciphertext: String,
)

/**
 * [mac] repeats the grant proof, so the granter learns the joiner really
 * decrypted the key instead of just claiming it did.
 */
@Serializable
data class PairAck(
    val did: String,
    val mac: String = "",
)

@Serializable
data class PairError(
    val code: String,
    val message: String,
)

/**
 * One page of a device's manifest for a round.
 *
 * Manifests are paged because a large `data/rime` can exceed one frame: a
 * page carries [paths] verbatim and the corresponding record maps, and the
 * receiver keeps reading until [last] is true.
 */
@Serializable
data class ManifestPage(
    val roundId: String,
    val deviceId: String,
    val deviceName: String,
    val generatedAt: Long,
    val last: Boolean,
    val files: Map<String, FileRecord> = emptyMap(),
    val tombstones: Map<String, Tombstone> = emptyMap(),
    val baseline: Map<String, BaselineEntry> = emptyMap(),
)

@Serializable
data class Stale(
    val path: String,
    val currentBaseline: String?,
)

@Serializable
data class SourceChanged(
    val path: String,
    val currentSha256: String,
)

@Serializable
data class FileRequest(
    val roundId: String,
    val path: String,
    /**
     * Hash the requester believes the holder has. The holder answers
     * SOURCE_CHANGED when it no longer matches, instead of sending content the
     * requester did not plan for.
     */
    val expectedSha256: String? = null,
    /** Receiver-side version observed during planning; null means absent. */
    val expectedTargetSha256: String? = null,
    val backupFirst: Boolean = false,
    val verifyExpectedTarget: Boolean = true,
)

@Serializable
data class FileMeta(
    val path: String,
    val size: Long,
    val sha256: String,
    val mtime: Long,
    /**
     * True when the receiver's own copy is modified, so it must keep the
     * losing version under `conflicts/<roundId>/` before overwriting.
     */
    val backupFirst: Boolean = false,
    /** Receiver-side version observed during planning; null means absent. */
    val expectedTargetSha256: String? = null,
    val verifyExpectedTarget: Boolean = true,
)

@Serializable
data class FileDone(
    val path: String,
    val sha256: String,
)

@Serializable
data class FileError(
    val path: String,
    val reason: String,
)

@Serializable
data class FileAck(
    val path: String,
    val sha256: String,
)

@Serializable
data class FileReady(
    val path: String,
    val sha256: String,
)

/**
 * FILE_CHUNK payload is binary: `[8-byte big-endian offset][chunk bytes]`.
 *
 * One file travels at a time and the path was named by the preceding
 * FILE_META, so repeating a long path in every 64 KiB chunk would be waste.
 */
object Chunk {
    const val OFFSET_BYTES = 8
    const val MAX_CHUNK_BYTES = 64 * 1024
    /** One file this protocol will move: generous for a dictionary, bounded for a hostile peer. */
    const val MAX_FILE_BYTES = 64L * 1024 * 1024

    fun encode(offset: Long, data: ByteArray, length: Int): ByteArray {
        val out = ByteArray(OFFSET_BYTES + length)
        for (i in 0 until OFFSET_BYTES) {
            out[i] = (offset ushr (8 * (7 - i))).toByte()
        }
        System.arraycopy(data, 0, out, OFFSET_BYTES, length)
        return out
    }

    fun decode(payload: ByteArray): Pair<Long, ByteArray> {
        if (payload.size < OFFSET_BYTES) {
            throw FrameFormatException("chunk shorter than its offset header")
        }
        var offset = 0L
        for (i in 0 until OFFSET_BYTES) {
            offset = (offset shl 8) or (payload[i].toLong() and 0xff)
        }
        return offset to payload.copyOfRange(OFFSET_BYTES, payload.size)
    }
}

@Serializable
data class DeleteRequest(
    val roundId: String,
    val path: String,
    val expectedSha256: String? = null,
)

@Serializable
data class DeleteResult(
    val path: String,
    val removed: Boolean,
)

@Serializable
data class DeployStatus(
    val roundId: String,
    val deployed: Boolean,
    val confirmed: Boolean,
    val detail: String = "",
)

/**
 * The coordinator's closing summary.
 *
 * [agreedAt] and [paths] are what let the peer advance its own baseline: the
 * coordinator's round timestamp is used by both devices, which is what makes
 * `agreedAt` comparable across devices instead of two local clocks.
 */
@Serializable
data class DoneMessage(
    val roundId: String,
    val agreedAt: Long,
    /** Paths the whole round agreed on; the peer advances exactly these. */
    val paths: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)

@Serializable
data class DoneAck(
    val roundId: String,
    val committed: Int,
)

@Serializable
data class DoneCommitAck(
    val roundId: String,
    val committed: Int,
)

@Serializable
data class ErrorMessage(
    val code: String,
    val message: String,
)

/**
 * Strict JSON for control frames: an unknown key means the peer is speaking a
 * version we do not understand, and guessing is worse than failing.
 */
val ControlJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}
