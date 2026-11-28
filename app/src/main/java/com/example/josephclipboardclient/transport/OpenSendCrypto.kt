package com.EntropicSoftwareLab.ClipboardShare.transport

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.KeyAgreement

/**
 * Ephemeral P-256 ECDH + HKDF-SHA256 + 4-digit SAS + HMAC accept proof for pairing-free LAN file
 * transfers (`OPEN1`). Pure JVM so unit tests run directly on the host against the cross-platform
 * golden vector.
 */
object OpenSendCrypto {

    private const val SPKI_LEN = 91
    private val HKDF_LABEL = "offbridge-open-v1".toByteArray(Charsets.UTF_8)
    private val CODE_LABEL = "code".toByteArray(Charsets.UTF_8)

    data class Keys(val sealKey: ByteArray, val authKey: ByteArray, val code: String)

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    fun encodePub(k: PublicKey): ByteArray = k.encoded

    fun decodePub(b: ByteArray): PublicKey? {
        if (b.size != SPKI_LEN) return null
        return try {
            val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b))
            if (pub is ECPublicKey && pub.params.curve.field.fieldSize == 256 && pub.encoded?.size == SPKI_LEN) {
                pub
            } else {
                null
            }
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

        val prefix = "OBOPEN1|$sessionId|".toByteArray(Charsets.UTF_8)
        val transcript = ByteArray(prefix.size + senderPub.size + receiverPub.size)
        System.arraycopy(prefix, 0, transcript, 0, prefix.size)
        System.arraycopy(senderPub, 0, transcript, prefix.size, senderPub.size)
        System.arraycopy(receiverPub, 0, transcript, prefix.size + senderPub.size, receiverPub.size)
        val transcriptHash = MessageDigest.getInstance("SHA-256").digest(transcript)

        val info = ByteArray(HKDF_LABEL.size + transcriptHash.size)
        System.arraycopy(HKDF_LABEL, 0, info, 0, HKDF_LABEL.size)
        System.arraycopy(transcriptHash, 0, info, HKDF_LABEL.size, transcriptHash.size)

        val okm = SessionCrypto.hkdfSha256(shared, info, 64)
        val sealKey = okm.copyOfRange(0, 32)
        val authKey = okm.copyOfRange(32, 64)

        val h = SessionCrypto.hmacSha256(authKey, CODE_LABEL)
        val u32 = ((h[0].toInt() and 0xFF) shl 24) or
            ((h[1].toInt() and 0xFF) shl 16) or
            ((h[2].toInt() and 0xFF) shl 8) or
            (h[3].toInt() and 0xFF)
        val n = u32 and 0x7fffffff
        val code = String.format(Locale.ROOT, "%04d", n % 10000)

        return Keys(sealKey = sealKey, authKey = authKey, code = code)
    }

    fun acceptProof(authKey: ByteArray, sessionId: String): ByteArray =
        SessionCrypto.hmacSha256(authKey, "OPEN_ACCEPT|$sessionId".toByteArray(Charsets.UTF_8))

    fun verify(expected: ByteArray, actual: ByteArray?): Boolean =
        actual != null && MessageDigest.isEqual(expected, actual)
}
