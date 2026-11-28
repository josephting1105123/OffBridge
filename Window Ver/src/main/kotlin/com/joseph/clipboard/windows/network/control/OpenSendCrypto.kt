package com.joseph.clipboard.windows.network.control

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.KeyAgreement

/**
 * OPEN1 pairing-free LAN file-send handshake crypto — byte-for-byte identical to Android's
 * `transport.OpenSendCrypto` (pinned by `OpenSendCryptoTest` on both platforms).
 *
 * Ephemeral P-256 ECDH per offer, sender key commitment before receiver key reveal, HKDF-SHA256
 * derivation bound to sessionId and both SPKI public keys, 4-digit SAS code, and HMAC accept proof.
 */
object OpenSendCrypto {
    private const val SPKI_LEN = 91
    private val HKDF_LABEL = "offbridge-open-v1".toByteArray(Charsets.UTF_8)
    private val CODE_LABEL = "code".toByteArray(Charsets.UTF_8)

    data class Keys(
        val sealKey: ByteArray,
        val authKey: ByteArray,
        val code: String,
    )

    fun newKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    fun encodePub(k: PublicKey): ByteArray = k.encoded

    fun decodePub(b: ByteArray): PublicKey? {
        if (b.size != SPKI_LEN) return null
        return try {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b))
            if (pub.encoded.size == SPKI_LEN) pub else null
        } catch (_: Exception) {
            null
        }
    }

    fun commit(senderPub: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(senderPub)

    fun derive(
        myPriv: PrivateKey,
        peerPub: PublicKey,
        sessionId: String,
        senderPub: ByteArray,
        receiverPub: ByteArray,
    ): Keys {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myPriv)
        ka.doPhase(peerPub, true)
        val shared = ka.generateSecret()

        val transcriptHash = MessageDigest.getInstance("SHA-256").apply {
            update("OBOPEN1|$sessionId|".toByteArray(Charsets.UTF_8))
            update(senderPub)
            update(receiverPub)
        }.digest()

        val okm = SessionCrypto.hkdfSha256(
            ikm = shared,
            info = HKDF_LABEL + transcriptHash,
            length = 64,
        )
        val sealKey = okm.copyOfRange(0, 32)
        val authKey = okm.copyOfRange(32, 64)

        val h = SessionCrypto.hmacSha256(authKey, CODE_LABEL)
        val raw = ((h[0].toInt() and 0xFF) shl 24) or
            ((h[1].toInt() and 0xFF) shl 16) or
            ((h[2].toInt() and 0xFF) shl 8) or
            (h[3].toInt() and 0xFF)
        val n = raw and 0x7fffffff
        val code = String.format(Locale.US, "%04d", n % 10000)

        return Keys(sealKey = sealKey, authKey = authKey, code = code)
    }

    fun acceptProof(authKey: ByteArray, sessionId: String): ByteArray =
        SessionCrypto.hmacSha256(authKey, "OPEN_ACCEPT|$sessionId".toByteArray(Charsets.UTF_8))

    fun verify(expected: ByteArray, actual: ByteArray?): Boolean =
        actual != null && MessageDigest.isEqual(expected, actual)
}
