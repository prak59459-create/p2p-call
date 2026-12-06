package app.p2pcall.client

import app.p2pcall.client.crypto.Crypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.Signature

/** server/test と iOS 側と同じ値になることを確認する(値は Node.js の crypto で生成) */
class CryptoTest {
    private val t = Crypto.transcript(
        ByteArray(65) { 1 }, ByteArray(65) { 2 }, ByteArray(16) { 3 },
        ByteArray(65) { 4 }, ByteArray(65) { 5 }, ByteArray(16) { 6 },
    )

    @Test fun sasAndPairId() {
        assertEquals("557599", Crypto.sas(t))
        assertEquals("12c604c6be539e661eea0f4aedd0ad0c", Crypto.pairId(t))
    }

    @Test fun sharedKeyAndOpen() {
        val k = Crypto.sharedKey(ByteArray(32) { 9 }, t)
        assertEquals("4ed7c7f6b6d994b1dd7b46f084a6565e9b912a3496010c062ca8f5a468564142", Crypto.hex(k))
        val box = Crypto.unb64u("BwcHBwcHBwcHBwcHJAY7ZerJY1pkSSjaUuJb8_WC6F3pEecobicOsA")
        assertEquals("{\"type\":\"x\"}", String(Crypto.open(k, box, "p2pcall-v1:abc".toByteArray())))
        val again = Crypto.seal(k, "hello".toByteArray(), "a".toByteArray())
        assertEquals("hello", String(Crypto.open(k, again, "a".toByteArray())))
    }

    @Test fun ecdhSymmetric() {
        val a = Crypto.newEphemeral()
        val b = Crypto.newEphemeral()
        val ab = Crypto.ecdh(a, Crypto.rawPublic(b.public as java.security.interfaces.ECPublicKey))
        val ba = Crypto.ecdh(b, Crypto.rawPublic(a.public as java.security.interfaces.ECPublicKey))
        assertArrayEquals(ab, ba)
    }

    @Test fun derToRaw() {
        val kp = Crypto.newEphemeral()
        repeat(20) {
            val s = Signature.getInstance("SHA256withECDSA")
            s.initSign(kp.private)
            s.update("m".toByteArray())
            val raw = Crypto.derToRaw(s.sign())
            assertEquals(64, raw.size)
            // raw → DER に戻して検証
            fun enc(x: ByteArray): ByteArray {
                var v = x.dropWhile { it == 0.toByte() }.toByteArray()
                if (v.isEmpty()) v = byteArrayOf(0)
                if (v[0] < 0) v = byteArrayOf(0) + v
                return byteArrayOf(2, v.size.toByte()) + v
            }
            val body = enc(raw.copyOfRange(0, 32)) + enc(raw.copyOfRange(32, 64))
            val der = byteArrayOf(0x30, body.size.toByte()) + body
            val v = Signature.getInstance("SHA256withECDSA")
            v.initVerify(kp.public)
            v.update("m".toByteArray())
            assert(v.verify(der))
        }
    }
}
