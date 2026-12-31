package com.navipilot.amap2tesla.privileged

import android.net.ssl.SSLSockets
import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/**
 * Android 11+ 无线调试配对协议客户端（TLS 1.3 + SPAKE2+ / Ed25519 + AES-128-GCM）。
 *
 * 严格对齐 AOSP `system/adb/pairing_auth` 与 `pairing_connection` 线缆协议：
 * 1. 建立 TLS 1.3 连接后通过 [SSLSockets.exportKeyingMaterial] 导出 `"adb-label"` 会话绑定材料；
 * 2. 将 6 位配对码与导出材料拼接后做 SPAKE2+（Ed25519 群）双向密钥协商；
 * 3. 用 HKDF-SHA256 派生 AES-128-GCM 密钥加密交换 8192 字节 `PeerInfo`（携带 RSA 公钥）。
 */
internal object AdbPairingProtocol {

    private const val CLIENT_NAME = "adb pair client\u0000"
    private const val SERVER_NAME = "adb pair server\u0000"
    private const val KEY_EXPORT_LABEL = "adb-label\u0000"
    private const val KEY_EXPORT_LEN = 64
    private const val HKDF_INFO = "adb pairing_auth aes-128-gcm key"
    private const val PACKET_VERSION: Byte = 1
    private const val TYPE_SPAKE2_MSG: Byte = 0
    private const val TYPE_PEER_INFO: Byte = 1
    private const val PEER_INFO_SIZE = 8192
    private const val PEER_TYPE_ADB_RSA_PUB_KEY: Byte = 0

    fun pair(host: String, port: Int, pairingCode: String, crypto: AdbCrypto) {
        require(pairingCode.length == 6 && pairingCode.all { it.isDigit() }) {
            "配对码必须是 6 位数字"
        }

        val sslSocket = (crypto.createSslContext().socketFactory.createSocket() as SSLSocket).apply {
            soTimeout = 10_000
            connect(InetSocketAddress(host, port), 8_000)
            enabledProtocols = arrayOf("TLSv1.3")
            startHandshake()
        }

        sslSocket.use { sock ->
            val exported = SSLSockets.exportKeyingMaterial(sock, KEY_EXPORT_LABEL, null, KEY_EXPORT_LEN)
                ?: error("TLS 会话未导出密钥绑定材料")
            val password = pairingCode.toByteArray(Charsets.UTF_8) + exported
            val client = Spake2Client(password)
            val input = DataInputStream(sock.inputStream)
            val output = DataOutputStream(sock.outputStream)

            writePacket(output, TYPE_SPAKE2_MSG, client.publicShare())
            val (serverType, serverShare) = readPacket(input)
            check(serverType == TYPE_SPAKE2_MSG) { "配对协议异常：期望 SPAKE2_MSG，收到 $serverType" }

            val sharedKey = client.processServerShare(serverShare)
            val aesKey = hkdfSha256(sharedKey, HKDF_INFO.toByteArray(Charsets.UTF_8), 16)

            val peerInfoPlain = ByteArray(PEER_INFO_SIZE)
            peerInfoPlain[0] = PEER_TYPE_ADB_RSA_PUB_KEY
            val pub = crypto.adbPublicKeyBytes
            System.arraycopy(pub, 0, peerInfoPlain, 1, minOf(pub.size, PEER_INFO_SIZE - 1))

            val encryptedPeerInfo = aesGcmEncrypt(aesKey, seq = 0L, peerInfoPlain)
            writePacket(output, TYPE_PEER_INFO, encryptedPeerInfo)

            val (replyType, encryptedReply) = readPacket(input)
            check(replyType == TYPE_PEER_INFO) { "配对协议异常：期望 PEER_INFO，收到 $replyType" }
            // 验证服务端 PeerInfo 可正常解密（校验 GCM Tag，确认配对码正确）
            try {
                aesGcmDecrypt(aesKey, seq = 0L, encryptedReply)
            } catch (t: Throwable) {
                val diag = "ep=$host:$port proto=${sock.session.protocol} " +
                    "suite=${sock.session.cipherSuite} exp=${exported.size} " +
                    "srv=${serverShare.size} reply=${encryptedReply.size}"
                throw IllegalStateException("${t.message} [$diag]", t)
            }
        }
    }

    private fun writePacket(out: DataOutputStream, type: Byte, payload: ByteArray) {
        out.writeByte(PACKET_VERSION.toInt())
        out.writeByte(type.toInt())
        out.writeInt(payload.size)
        out.write(payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream): Pair<Byte, ByteArray> {
        val ver = input.readByte()
        check(ver == PACKET_VERSION) { "不支持的配对协议版本: $ver" }
        val type = input.readByte()
        val len = input.readInt()
        check(len in 1..65536) { "非法配对载荷长度: $len" }
        val payload = ByteArray(len)
        input.readFully(payload)
        return type to payload
    }

    internal fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
        val extractMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        }
        val prk = extractMac.doFinal(ikm)
        val expandMac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(prk, "HmacSHA256"))
        }
        expandMac.update(info)
        expandMac.update(0x01.toByte())
        return expandMac.doFinal().copyOf(length)
    }

    private fun aesGcmEncrypt(key: ByteArray, seq: Long, plaintext: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, seq: Long, ciphertext: ByteArray): ByteArray {
        val iv = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    /**
     * 纯 Kotlin Ed25519 SPAKE2+ 实现（与 BoringSSL `spake25519.c` 同构）。
     * 公开 `Spake2Client` / `Spake2ServerForTest` 以便 JVM 单测双向验证。
     */
    internal class Spake2Client(
        passwordBytes: ByteArray,
        private val myName: ByteArray = CLIENT_NAME.toByteArray(Charsets.UTF_8),
        private val theirName: ByteArray = SERVER_NAME.toByteArray(Charsets.UTF_8),
        randomBytes: ByteArray = java.security.SecureRandom().generateSeed(64),
    ) {
        private val pwHash = sha512(passwordBytes)
        private val w = reduceScalar(pwHash)
        private val x = reduceScalar(randomBytes)
        private val myMsg = Ed25519.encode(Ed25519.add(Ed25519.scalarMultBase(x), Ed25519.scalarMult(Ed25519.M, w)))

        fun publicShare(): ByteArray = myMsg.copyOf()

        fun processServerShare(theirMsg: ByteArray): ByteArray {
            val s = Ed25519.decode(theirMsg)
            val wn = Ed25519.scalarMult(Ed25519.N, w)
            val diff = Ed25519.sub(s, wn)
            val k = Ed25519.scalarMult(diff, x)
            val kBytes = Ed25519.encode(k)
            return computeTranscriptKey(myName, theirName, myMsg, theirMsg, kBytes, pwHash)
        }
    }

    internal class Spake2ServerForTest(
        passwordBytes: ByteArray,
        private val myName: ByteArray = SERVER_NAME.toByteArray(Charsets.UTF_8),
        private val theirName: ByteArray = CLIENT_NAME.toByteArray(Charsets.UTF_8),
        randomBytes: ByteArray = java.security.SecureRandom().generateSeed(64),
    ) {
        private val pwHash = sha512(passwordBytes)
        private val w = reduceScalar(pwHash)
        private val y = reduceScalar(randomBytes)
        private val myMsg = Ed25519.encode(Ed25519.add(Ed25519.scalarMultBase(y), Ed25519.scalarMult(Ed25519.N, w)))

        fun publicShare(): ByteArray = myMsg.copyOf()

        fun processClientShare(theirMsg: ByteArray): ByteArray {
            val t = Ed25519.decode(theirMsg)
            val wm = Ed25519.scalarMult(Ed25519.M, w)
            val diff = Ed25519.sub(t, wm)
            val k = Ed25519.scalarMult(diff, y)
            val kBytes = Ed25519.encode(k)
            return computeTranscriptKey(theirName, myName, theirMsg, myMsg, kBytes, pwHash)
        }
    }

    private fun computeTranscriptKey(
        aliceName: ByteArray,
        bobName: ByteArray,
        aliceMsg: ByteArray,
        bobMsg: ByteArray,
        kBytes: ByteArray,
        pwHash: ByteArray,
    ): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        fun feed(bytes: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bytes.size.toLong()).array()
            md.update(lenBuf)
            md.update(bytes)
        }
        feed(aliceName)
        feed(bobName)
        feed(aliceMsg)
        feed(bobMsg)
        feed(kBytes)
        feed(pwHash)
        return md.digest()
    }

    private fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    private fun reduceScalar(leBytes: ByteArray): BigInteger {
        val be = leBytes.reversedArray()
        return BigInteger(1, be).mod(Ed25519.L)
    }

    /** 最小完备 Ed25519 群运算（大整数模运算实现，专供配对握手使用）。 */
    internal object Ed25519 {
        val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        val L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val D: BigInteger = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        data class Point(val x: BigInteger, val y: BigInteger)

        val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE)

        val B: Point by lazy {
            val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val x = recoverX(y, parity = 0)
            Point(x, y)
        }

        // BoringSSL crypto/curve25519/spake25519.c Ed25519 constants M and N
        val M: Point by lazy {
            decode(hexToBytes("932581b409222652499d92cdece394a3ae5e1cb85cb870ac3030bbe477112ed1"))
        }
        val N: Point by lazy {
            decode(hexToBytes("2d803ae3e80adc51cab57648e5becb4bef79f45fd130ca4f497ddb623b76ce84"))
        }

        fun isOnCurve(pt: Point): Boolean {
            val x2 = pt.x.multiply(pt.x).mod(P)
            val y2 = pt.y.multiply(pt.y).mod(P)
            val lhs = y2.subtract(x2).mod(P)
            val rhs = BigInteger.ONE.add(D.multiply(x2).mod(P).multiply(y2)).mod(P)
            return lhs == rhs
        }

        fun add(p1: Point, p2: Point): Point {
            val x1x2 = p1.x.multiply(p2.x).mod(P)
            val y1y2 = p1.y.multiply(p2.y).mod(P)
            val dx1x2y1y2 = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P)

            val xNum = p1.x.multiply(p2.y).add(p1.y.multiply(p2.x)).mod(P)
            val xDen = BigInteger.ONE.add(dx1x2y1y2).mod(P)
            val yNum = y1y2.add(x1x2).mod(P)
            val yDen = BigInteger.ONE.subtract(dx1x2y1y2).mod(P)

            return Point(
                xNum.multiply(xDen.modInverse(P)).mod(P),
                yNum.multiply(yDen.modInverse(P)).mod(P),
            )
        }

        fun negate(pt: Point): Point = Point(pt.x.negate().mod(P), pt.y)

        fun sub(p1: Point, p2: Point): Point = add(p1, negate(p2))

        fun scalarMultBase(s: BigInteger): Point = scalarMult(B, s)

        fun scalarMult(pt: Point, scalar: BigInteger): Point {
            var acc = IDENTITY
            var cur = pt
            val k = scalar.mod(L)
            for (i in 0 until k.bitLength()) {
                if (k.testBit(i)) acc = add(acc, cur)
                cur = add(cur, cur)
            }
            return acc
        }

        fun encode(pt: Point): ByteArray {
            val out = ByteArray(32)
            val yBytes = pt.y.toByteArray()
            for (i in yBytes.indices) {
                val pos = yBytes.size - 1 - i
                if (i < 32) out[i] = yBytes[pos]
            }
            if (pt.x.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            } else {
                out[31] = (out[31].toInt() and 0x7F).toByte()
            }
            return out
        }

        fun decode(bytes: ByteArray): Point {
            require(bytes.size == 32) { "Ed25519 点编码必须为 32 字节" }
            val copy = bytes.copyOf()
            val parity = (copy[31].toInt() ushr 7) and 1
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val y = BigInteger(1, copy.reversedArray())
            require(y < P) { "无效 Ed25519 y 坐标" }
            val x = recoverX(y, parity)
            val pt = Point(x, y)
            require(isOnCurve(pt)) { "解码点不在 Ed25519 曲线上" }
            return pt
        }

        private fun recoverX(y: BigInteger, parity: Int): BigInteger {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val v3 = v.pow(3).mod(P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            var x = u.multiply(v3).mod(P).multiply(
                u.multiply(v7).modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)
            ).mod(P)
            val vx2 = v.multiply(x).mod(P).multiply(x).mod(P)
            if (vx2 != u) {
                x = x.multiply(SQRT_M1).mod(P)
            }
            if ((x.and(BigInteger.ONE).toInt()) != parity) {
                x = x.negate().mod(P)
            }
            return x
        }

        private fun hexToBytes(hex: String): ByteArray =
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
