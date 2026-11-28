package com.EntropicSoftwareLab.ClipboardShare.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

class OpenSendCryptoTest {

    private fun b64(s: String): ByteArray = Base64.getDecoder().decode(s)

    private fun decodePriv(b64Pkcs8: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b64(b64Pkcs8)))

    @Test
    fun `public keys round-trip through decodePub and encodePub`() {
        val senderBytes = b64(SENDER_PUB_SPKI)
        val receiverBytes = b64(RECEIVER_PUB_SPKI)
        assertEquals(91, senderBytes.size)
        assertEquals(91, receiverBytes.size)

        val senderPub = OpenSendCrypto.decodePub(senderBytes)
        val receiverPub = OpenSendCrypto.decodePub(receiverBytes)
        assertNotNull(senderPub)
        assertNotNull(receiverPub)

        assertArrayEquals(senderBytes, OpenSendCrypto.encodePub(checkNotNull(senderPub)))
        assertArrayEquals(receiverBytes, OpenSendCrypto.encodePub(checkNotNull(receiverPub)))
    }

    @Test
    fun `commit matches golden vector`() {
        val senderBytes = b64(SENDER_PUB_SPKI)
        assertArrayEquals(b64(EXPECTED_COMMIT), OpenSendCrypto.commit(senderBytes))
    }

    @Test
    fun `ecdh shared secret and derive from both sides match golden vector`() {
        val senderPriv = decodePriv(SENDER_PRIV_PKCS8)
        val receiverPriv = decodePriv(RECEIVER_PRIV_PKCS8)
        val senderPubBytes = b64(SENDER_PUB_SPKI)
        val receiverPubBytes = b64(RECEIVER_PUB_SPKI)
        val senderPub = checkNotNull(OpenSendCrypto.decodePub(senderPubBytes))
        val receiverPub = checkNotNull(OpenSendCrypto.decodePub(receiverPubBytes))

        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(senderPriv)
        ka.doPhase(receiverPub, true)
        assertArrayEquals(b64(EXPECTED_SHARED_SECRET), ka.generateSecret())

        val senderKeys = OpenSendCrypto.derive(
            myPriv = senderPriv,
            peerPub = receiverPub,
            sessionId = SESSION_ID,
            senderPub = senderPubBytes,
            receiverPub = receiverPubBytes,
        )
        val receiverKeys = OpenSendCrypto.derive(
            myPriv = receiverPriv,
            peerPub = senderPub,
            sessionId = SESSION_ID,
            senderPub = senderPubBytes,
            receiverPub = receiverPubBytes,
        )

        val expectedSeal = b64(EXPECTED_SEAL_KEY)
        val expectedAuth = b64(EXPECTED_AUTH_KEY)

        assertArrayEquals(expectedSeal, senderKeys.sealKey)
        assertArrayEquals(expectedAuth, senderKeys.authKey)
        assertEquals(EXPECTED_CODE, senderKeys.code)

        assertArrayEquals(expectedSeal, receiverKeys.sealKey)
        assertArrayEquals(expectedAuth, receiverKeys.authKey)
        assertEquals(EXPECTED_CODE, receiverKeys.code)
    }

    @Test
    fun `acceptProof matches golden vector and verify rejects bit flips`() {
        val authKey = b64(EXPECTED_AUTH_KEY)
        val proof = OpenSendCrypto.acceptProof(authKey, SESSION_ID)
        assertArrayEquals(b64(EXPECTED_ACCEPT_PROOF), proof)
        assertTrue(OpenSendCrypto.verify(b64(EXPECTED_ACCEPT_PROOF), proof))

        val flipped = proof.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFalse(OpenSendCrypto.verify(proof, flipped))
        assertFalse(OpenSendCrypto.verify(proof, null))
    }

    @Test
    fun `decodePub returns null for 90 bytes and garbage`() {
        val valid = b64(SENDER_PUB_SPKI)
        assertNull(OpenSendCrypto.decodePub(valid.copyOf(90)))
        assertNull(OpenSendCrypto.decodePub(ByteArray(90)))
        assertNull(OpenSendCrypto.decodePub(ByteArray(91)))
        val corrupted = valid.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        assertNull(OpenSendCrypto.decodePub(corrupted))
    }

    @Test
    fun `fresh keypairs derive matching keys`() {
        val s = OpenSendCrypto.newKeyPair()
        val r = OpenSendCrypto.newKeyPair()
        val sPub = OpenSendCrypto.encodePub(s.public)
        val rPub = OpenSendCrypto.encodePub(r.public)
        assertEquals(91, sPub.size)
        assertEquals(91, rPub.size)

        val kS = OpenSendCrypto.derive(s.private, checkNotNull(OpenSendCrypto.decodePub(rPub)), SESSION_ID, sPub, rPub)
        val kR = OpenSendCrypto.derive(r.private, checkNotNull(OpenSendCrypto.decodePub(sPub)), SESSION_ID, sPub, rPub)
        assertArrayEquals(kS.sealKey, kR.sealKey)
        assertArrayEquals(kS.authKey, kR.authKey)
        assertEquals(kS.code, kR.code)
        assertEquals(4, kS.code.length)
    }

    companion object {
        private const val SESSION_ID = "3f2b9c1e-7a44-4d0e-9b1a-5c6d7e8f9a0b"
        private const val SENDER_PRIV_PKCS8 =
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgVX+ehuvG4frtewXeboFLDzfEu75h7RzCT/cXmg7B+kyhRANCAAQSPgOXpXT1CcNcNu/Plreewl4I+9taR2x+Zil2tc3DMamDm7w0e5oVET9QetUXFvVPEX+SnMdSGyPmqTu0L7yF"
        private const val RECEIVER_PRIV_PKCS8 =
            "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgK0sdNOH95HgDEPIslEiwDYIAZUbzcwwx0wiNHuy9/J+hRANCAATT0yTDMiTHtOmkRPH/ky/hbqk0PzzTeejkFabWPBGG6lrNPRukCxOnXSqcH/dylTWTa1W6RyX5OfDbICXghVXZ"
        private const val SENDER_PUB_SPKI =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEEj4Dl6V09QnDXDbvz5a3nsJeCPvbWkdsfmYpdrXNwzGpg5u8NHuaFRE/UHrVFxb1TxF/kpzHUhsj5qk7tC+8hQ=="
        private const val RECEIVER_PUB_SPKI =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE09MkwzIkx7TppETx/5Mv4W6pND8803no5BWm1jwRhupazT0bpAsTp10qnB/3cpU1k2tVukcl+Tnw2yAl4IVV2Q=="
        private const val EXPECTED_COMMIT = "4GBd1dCvTJz0acbM0LBQ7qCKyirypXJMvnT5moOvrzY="
        private const val EXPECTED_SHARED_SECRET = "Vij2zn//XcabluiD7DJh/38imjrfQGTeUgtgNAStzhY="
        private const val EXPECTED_SEAL_KEY = "drkcLeZ1gTMt2zHv81Xp88gTkrgv5hdNbao2qgcb63c="
        private const val EXPECTED_AUTH_KEY = "4eJUPTedsUqh3jmv2bRAUN4bCL0mtCJcRtnqKfxDkaQ="
        private const val EXPECTED_CODE = "5426"
        private const val EXPECTED_ACCEPT_PROOF = "wMNl+gfxKKyfemmCgtBp6bcuUpzcLSPpRkl8pa2GXeA="
    }
}
