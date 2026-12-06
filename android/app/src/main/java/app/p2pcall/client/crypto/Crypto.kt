package app.p2pcall.client.crypto

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** docs/PROTOCOL.md 1・2・4章の暗号処理。Android 依存なし(JVM 単体テスト可能)。 */
object Crypto {
    private val rng = SecureRandom()

    fun b64u(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun unb64u(s: String): ByteArray = Base64.getUrlDecoder().decode(s)
    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }
    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    /** EC 公開鍵 → 非圧縮 65 byte */
    fun rawPublic(pub: ECPublicKey): ByteArray {
        fun pad(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return when {
                b.size == 32 -> b
                b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
                else -> ByteArray(32 - b.size) + b
            }
        }
        return byteArrayOf(4) + pad(pub.w.affineX) + pad(pub.w.affineY)
    }

    fun deviceId(signPubRaw: ByteArray): String = hex(sha256(signPubRaw)).substring(0, 32)

    /** DER 形式の ECDSA 署名 → r‖s 64 byte */
    fun derToRaw(der: ByteArray): ByteArray {
        var i = 2
        if (der[1].toInt() and 0x80 != 0) i = 2 + (der[1].toInt() and 0x7f)
        require(der[i] == 0x02.toByte())
        val rLen = der[i + 1].toInt()
        val r = der.copyOfRange(i + 2, i + 2 + rLen)
        i += 2 + rLen
        require(der[i] == 0x02.toByte())
        val sLen = der[i + 1].toInt()
        val s = der.copyOfRange(i + 2, i + 2 + sLen)
        fun fix(x: ByteArray): ByteArray {
            val t = x.dropWhile { it == 0.toByte() }.toByteArray()
            return ByteArray(32 - t.size) + t
        }
        return fix(r) + fix(s)
    }

    fun newEphemeral(): KeyPair {
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"))
        return g.generateKeyPair()
    }

    fun ecdh(mine: KeyPair, peerRaw: ByteArray): ByteArray {
        require(peerRaw.size == 65 && peerRaw[0] == 4.toByte()) { "bad public key" }
        val params = (mine.public as ECPublicKey).params
        val point = ECPoint(BigInteger(1, peerRaw.copyOfRange(1, 33)), BigInteger(1, peerRaw.copyOfRange(33, 65)))
        val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(mine.private)
        ka.doPhase(peer, true)
        return ka.generateSecret()
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** HKDF-SHA256(L ≦ 32) */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val prk = hmac(salt, ikm)
        return hmac(prk, info + byteArrayOf(1)).copyOf(len)
    }

    /** ペアリング記録 T */
    fun transcript(
        aSign: ByteArray, aEph: ByteArray, aNonce: ByteArray,
        cSign: ByteArray, cEph: ByteArray, cNonce: ByteArray,
    ): ByteArray = "p2pcall-v1".toByteArray() + aSign + aEph + aNonce + cSign + cEph + cNonce

    fun sas(t: ByteArray): String {
        val h = sha256("sas".toByteArray(), t)
        val v = ByteBuffer.wrap(h, 0, 4).int.toLong() and 0xffffffffL
        return "%06d".format(v % 1_000_000L)
    }

    fun sharedKey(ecdhSecret: ByteArray, t: ByteArray): ByteArray =
        hkdf(ecdhSecret, sha256(t), "p2pcall-v1-e2e".toByteArray())

    fun pairId(t: ByteArray): String = hex(sha256("pair".toByteArray(), t)).substring(0, 32)

    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val iv = random(12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(aad)
        return iv + c.doFinal(plaintext)
    }

    fun open(key: ByteArray, box: ByteArray, aad: ByteArray): ByteArray {
        require(box.size > 28)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, box.copyOfRange(0, 12)))
        c.updateAAD(aad)
        return c.doFinal(box.copyOfRange(12, box.size))
    }
}
