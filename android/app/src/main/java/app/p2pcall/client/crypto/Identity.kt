package app.p2pcall.client.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android Keystore に保存した端末の署名鍵と、共有鍵を包む AES 鍵 */
object Identity {
    private const val SIGN_ALIAS = "p2pcall.sign"
    private const val WRAP_ALIAS = "p2pcall.wrap"
    private val ks: KeyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    @Synchronized
    private fun ensureSignKey() {
        if (ks.containsAlias(SIGN_ALIAS)) return
        val g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        g.initialize(
            KeyGenParameterSpec.Builder(SIGN_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        g.generateKeyPair()
    }

    fun signPubRaw(): ByteArray {
        ensureSignKey()
        return Crypto.rawPublic(ks.getCertificate(SIGN_ALIAS).publicKey as ECPublicKey)
    }

    fun signPub(): String = Crypto.b64u(signPubRaw())
    fun deviceId(): String = Crypto.deviceId(signPubRaw())

    fun sign(message: String): String {
        ensureSignKey()
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(ks.getKey(SIGN_ALIAS, null) as PrivateKey)
        s.update(message.toByteArray())
        return Crypto.b64u(Crypto.derToRaw(s.sign()))
    }

    /** ペアリング解除時に署名鍵も作り直す(古い登録を確実に無効にする) */
    fun resetSignKey() {
        if (ks.containsAlias(SIGN_ALIAS)) ks.deleteEntry(SIGN_ALIAS)
        ensureSignKey()
    }

    @Synchronized
    private fun wrapKey(): SecretKey {
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return g.generateKey()
    }

    fun wrap(secret: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrapKey())
        return Crypto.b64u(c.iv + c.doFinal(secret))
    }

    fun unwrap(blob: String): ByteArray {
        val b = Crypto.unb64u(blob)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, b.copyOfRange(0, 12)))
        return c.doFinal(b.copyOfRange(12, b.size))
    }
}
