/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync.crypto

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * ECDH on P-256, the one curve every API 23 device can do.
 *
 * Only used for pairing: the long-lived session key comes from the group
 * key, so an ECDH failure cannot silently downgrade an established group.
 */
object Ecdh {

    private const val CURVE = "secp256r1"
    private const val ALGORITHM = "EC"

    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance(ALGORITHM)
        generator.initialize(ECGenParameterSpec(CURVE))
        return generator.generateKeyPair()
    }

    /** X.509 SubjectPublicKeyInfo, which is what travels on the wire. */
    fun encodePublicKey(key: PublicKey): ByteArray = key.encoded

    /**
     * @throws java.security.GeneralSecurityException when the peer key is
     *   malformed or is not on this curve.
     */
    fun sharedSecret(privateKey: java.security.PrivateKey, peerPublic: ByteArray): ByteArray {
        val keyFactory = java.security.KeyFactory.getInstance(ALGORITHM)
        val peer = keyFactory.generatePublic(
            java.security.spec.X509EncodedKeySpec(peerPublic)
        )
        return sharedSecret(privateKey, peer)
    }

    fun sharedSecret(privateKey: java.security.PrivateKey, peerPublic: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublic, true)
        return agreement.generateSecret()
    }

    /**
     * A P-256 public key is 91 bytes in X.509 form. Bounding the length before
     * handing it to `KeyFactory` keeps a hostile 1 MiB blob from being parsed
     * by the provider.
     */
    const val MAX_PUBLIC_KEY_BYTES = 200
}
