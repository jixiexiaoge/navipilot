package com.navipilot.amap2tesla.privileged

import android.content.Context
import android.util.Base64
import com.jixiexiaoge.drivingassist.core.SecurePrefs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * ADB 无线调试本地 RSA 密钥与自签名 X.509 证书管理。
 *
 * 密钥持久化在 [SecurePrefs] 中：首次配对成功后，后续手机重启只要密钥不变，
 * `_adb-tls-connect._tcp` 即可直接 TLS 握手重连，无需再次输入 6 位配对码。
 */
internal class AdbCrypto private constructor(
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val adbPublicKeyBytes: ByteArray,
) {
    fun createSslContext(): SSLContext {
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(ALIAS)

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = if (keyTypes == null || keyTypes.any { it == "RSA" }) ALIAS else null

            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = if (keyTypes == null || keyTypes.any { it == "RSA" }) ALIAS else null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == ALIAS) arrayOf(certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == ALIAS) privateKey else null
        }

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        return SSLContext.getInstance("TLSv1.3").apply {
            init(arrayOf(keyManager), trustAll, null)
        }
    }

    /** 为非 TLS 的传统 `A_AUTH` 质询签名 20 字节 SHA-1 令牌（对齐 AOSP/Stellar `AdbKey.sign`）。 */
    fun signAdbAuthToken(token: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(ADB_TOKEN_PADDING)
        return cipher.doFinal(token)
    }

    companion object {
        private val ADB_TOKEN_PADDING = byteArrayOf(
            0x00, 0x01, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x00,
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00,
            0x04, 0x14,
        )
        private const val ALIAS = "cp_adb_key"
        private const val PREF_PRIV = "adb_tls_priv_pkcs8"
        private const val PREF_CERT = "adb_tls_cert_der"
        private const val ADB_RSA_MODULUS_BYTES = 256
        private const val ADB_RSA_MODULUS_WORDS = ADB_RSA_MODULUS_BYTES / 4

        @Volatile
        private var cached: AdbCrypto? = null

        fun loadOrCreate(context: Context): AdbCrypto {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val prefs = SecurePrefs.get(context.applicationContext)
                val privB64 = prefs.getString(PREF_PRIV, null)
                val certB64 = prefs.getString(PREF_CERT, null)
                if (!privB64.isNullOrBlank() && !certB64.isNullOrBlank()) {
                    runCatching {
                        val privBytes = Base64.decode(privB64, Base64.NO_WRAP)
                        val certBytes = Base64.decode(certB64, Base64.NO_WRAP)
                        val privKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(privBytes))
                        val cert = CertificateFactory.getInstance("X.509")
                            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                        val pub = cert.publicKey as RSAPublicKey
                        return AdbCrypto(privKey, cert, encodeAdbPublicKey(pub)).also { cached = it }
                    }
                }
                val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val certBytes = buildSelfSignedCertDer(kp)
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                val pub = kp.public as RSAPublicKey
                prefs.edit()
                    .putString(PREF_PRIV, Base64.encodeToString(kp.private.encoded, Base64.NO_WRAP))
                    .putString(PREF_CERT, Base64.encodeToString(certBytes, Base64.NO_WRAP))
                    .apply()
                return AdbCrypto(kp.private, cert, encodeAdbPublicKey(pub)).also { cached = it }
            }
        }

        /** 编码 AOSP 524 字节 RSAPublicKey 结构并转为 `base64 user@host\0`。 */
        internal fun encodeAdbPublicKey(publicKey: RSAPublicKey): ByteArray {
            val n = publicKey.modulus
            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0Inv = n.mod(r32).modInverse(r32).negate().mod(r32)
            val r = BigInteger.ONE.shiftLeft(2048)
            val rr = r.multiply(r).mod(n)

            val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(ADB_RSA_MODULUS_WORDS)
            buf.putInt(n0Inv.toInt())
            writeLittleEndianWords(buf, n)
            writeLittleEndianWords(buf, rr)
            buf.putInt(publicKey.publicExponent.toInt())

            val b64 = java.util.Base64.getEncoder().encodeToString(buf.array())
            return "$b64 cpdazi@android\u0000".toByteArray(Charsets.UTF_8)
        }

        private fun writeLittleEndianWords(buf: ByteBuffer, value: BigInteger) {
            var v = value
            val mask = BigInteger.valueOf(0xFFFFFFFFL)
            repeat(ADB_RSA_MODULUS_WORDS) {
                buf.putInt(v.and(mask).toInt())
                v = v.shiftRight(32)
            }
        }

        /** 生成最小合法 DER X.509 v3 自签名证书（不依赖 BouncyCastle）。 */
        internal fun buildSelfSignedCertDer(keyPair: KeyPair): ByteArray {
            val sha256WithRsaOid = derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B))
            val algId = derSeq(sha256WithRsaOid + byteArrayOf(0x05, 0x00))
            val commonNameOid = derOid(byteArrayOf(0x55, 0x04, 0x03))
            val cnAttr = derSeq(commonNameOid + derUtf8String("CPdazi"))
            val name = derSeq(derSet(cnAttr))
            val validity = derSeq(derUtcTime("240101000000Z") + derUtcTime("490101000000Z"))
            val version = derExplicit(0, derInteger(BigInteger.valueOf(2)))
            val serial = derInteger(BigInteger.valueOf(System.currentTimeMillis().coerceAtLeast(1L)))
            val spki = keyPair.public.encoded

            val tbs = derSeq(version + serial + algId + name + validity + name + spki)
            val sigBytes = Signature.getInstance("SHA256withRSA").run {
                initSign(keyPair.private)
                update(tbs)
                sign()
            }
            val sigBitString = derBitString(sigBytes)
            return derSeq(tbs + algId + sigBitString)
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 128 -> out.write(len)
                len <= 0xFF -> { out.write(0x81); out.write(len) }
                len <= 0xFFFF -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xFF) }
                else -> { out.write(0x83); out.write(len shr 16); out.write((len shr 8) and 0xFF); out.write(len and 0xFF) }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun derSeq(content: ByteArray) = derTag(0x30, content)
        private fun derSet(content: ByteArray) = derTag(0x31, content)
        private fun derExplicit(tagNo: Int, content: ByteArray) = derTag(0xA0 or tagNo, content)
        private fun derOid(encodedOid: ByteArray) = derTag(0x06, encodedOid)
        private fun derUtf8String(s: String) = derTag(0x0C, s.toByteArray(Charsets.UTF_8))
        private fun derUtcTime(s: String) = derTag(0x17, s.toByteArray(Charsets.US_ASCII))
        private fun derInteger(v: BigInteger) = derTag(0x02, v.toByteArray())
        private fun derBitString(bytes: ByteArray) = derTag(0x03, byteArrayOf(0x00) + bytes)
    }
}
