/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.fcitx.fcitx5.android.lib.sync.crypto.Pairing
import org.fcitx.fcitx5.android.lib.sync.state.AtomicFiles
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the group key encrypted at rest.
 *
 * The key itself never leaves the device, so a sync only works between devices
 * that actually paired. It is wrapped by an AndroidKeyStore key rather than
 * stored raw: `adb backup` and a shared external-files directory both expose
 * files under `data/`, and a plaintext 32-byte secret there would be a
 * standing invitation.
 *
 * File layout: `[1 byte format][12 byte IV][ciphertext + 16 byte tag]`.
 */
object GroupKeyStore {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "rime_lan_sync_group_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val FORMAT_V1 = 1
    private const val AAD = "rime-lan-sync/group-key/v1"

    fun save(key: ByteArray, target: File = RimeSyncPaths.keyFile) {
        require(key.size == Pairing.GROUP_KEY_BYTES) {
            "group key must be ${Pairing.GROUP_KEY_BYTES} bytes"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // AndroidKeyStore enforces randomized encryption by default and
        // rejects caller-supplied GCM IVs on some devices. Let the provider
        // create the IV, then persist that exact value beside the ciphertext.
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val iv = cipher.iv
        if (iv == null || iv.size != IV_BYTES) {
            throw IOException("系统密钥库生成了无效的 AES-GCM IV")
        }
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val sealed = cipher.doFinal(key)
        AtomicFiles.write(target, byteArrayOf(FORMAT_V1.toByte()) + iv + sealed)
    }

    /** @return null when there is no key, or it no longer decrypts. */
    fun load(source: File = RimeSyncPaths.keyFile): ByteArray? {
        if (!source.isFile) return null
        val raw = runCatching { source.readBytes() }.getOrNull() ?: return null
        if (raw.size <= 1 + IV_BYTES || raw[0].toInt() != FORMAT_V1) return null
        val iv = raw.copyOfRange(1, 1 + IV_BYTES)
        val sealed = raw.copyOfRange(1 + IV_BYTES, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        return runCatching {
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val plain = cipher.doFinal(sealed)
            if (plain.size == Pairing.GROUP_KEY_BYTES) plain else null
        }.getOrNull()
    }

    fun clear(target: File = RimeSyncPaths.keyFile) {
        runCatching { target.delete() }
        runCatching {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }
                .takeIf { it.containsAlias(ALIAS) }?.deleteEntry(ALIAS)
        }
    }

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // The key has to work while the screen is locked: a sync can start
            // from a notification-led flow with the device still locked.
            builder.setInvalidatedByBiometricEnrollment(false)
        }
        return try {
            generator.init(builder.build())
            generator.generateKey()
        } catch (e: Exception) {
            throw IOException("无法使用系统密钥库保护同步密钥：${e.message}", e)
        }
    }
}
