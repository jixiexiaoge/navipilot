package com.navipilot.amap2tesla.privileged

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

/**
 * ADB over TLS 1.3 (`A_CNXN -> A_STLS -> TLS upgrade`) 客户端。
 *
 * 严格遵循 AOSP `adbd` 无线调试连接协议（同 Stellar `AdbClient.kt`）：
 * 1. 先建明文 TCP 连接并发送 `A_CNXN`；
 * 2. 若 `adbd` 返回 `A_STLS`，客户端回发 `A_STLS` 并将该 TCP Socket 升级为 TLS 1.3 后再读 `A_CNXN`；
 * 3. 若 `adbd` 返回 `A_AUTH`（非 TLS 端口如 5051），先尝试签名令牌认证。
 */
internal object AdbTlsClient {

    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_AUTH = 0x48545541
    private const val CMD_STLS = 0x534c5453
    private const val CMD_OPEN = 0x4e45504f
    private const val CMD_OKAY = 0x59414b4f
    private const val CMD_CLSE = 0x45534c43
    private const val CMD_WRTE = 0x45545257
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3
    private const val STLS_VERSION = 0x01000000
    private const val ADB_VERSION = 0x01000001
    private const val MAX_DATA = 1024 * 1024

    class AdbAuthRequiredException(message: String) : IllegalStateException(message)

    private data class AdbMessage(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    fun runShellCommand(
        host: String,
        port: Int,
        command: String,
        crypto: AdbCrypto,
        timeoutMs: Int = 8_000,
    ): String {
        val plainSocket = Socket().apply {
            tcpNoDelay = true
            soTimeout = timeoutMs
            connect(InetSocketAddress(host, port), timeoutMs)
        }
        var tlsSocket: SSLSocket? = null

        try {
            var input = DataInputStream(plainSocket.getInputStream())
            var output = DataOutputStream(plainSocket.getOutputStream())

            writeMessage(output, CMD_CNXN, ADB_VERSION, MAX_DATA, "host::\u0000".toByteArray(Charsets.UTF_8))
            var msg = readMessage(input)

            if (msg.command == CMD_STLS) {
                writeMessage(output, CMD_STLS, STLS_VERSION, 0, ByteArray(0))
                val sslSock = (crypto.createSslContext().socketFactory.createSocket(
                    plainSocket,
                    host,
                    port,
                    true,
                ) as SSLSocket).apply {
                    soTimeout = timeoutMs
                    enabledProtocols = arrayOf("TLSv1.3")
                    startHandshake()
                }
                tlsSocket = sslSock
                input = DataInputStream(sslSock.inputStream)
                output = DataOutputStream(sslSock.outputStream)
                msg = try {
                    readMessage(input)
                } catch (t: Throwable) {
                    throw AdbAuthRequiredException("设备尚未信任此配对密钥（${t.message}），需先完成 6 位配对码配对")
                }
            } else if (msg.command == CMD_AUTH) {
                writeMessage(output, CMD_AUTH, AUTH_SIGNATURE, 0, crypto.signAdbAuthToken(msg.payload))
                msg = readMessage(input)
                if (msg.command != CMD_CNXN) {
                    writeMessage(output, CMD_AUTH, AUTH_RSAPUBLICKEY, 0, crypto.adbPublicKeyBytes)
                    msg = readMessage(input)
                }
            }

            if (msg.command == CMD_AUTH) {
                throw AdbAuthRequiredException("设备尚未信任此配对密钥，需先完成一次 6 位配对码配对")
            }
            check(msg.command == CMD_CNXN) { "ADB 握手失败，收到指令 0x${msg.command.toString(16)}" }

            val localId = 1
            writeMessage(output, CMD_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))

            val openReply = readMessage(input)
            val outBuf = ByteArrayOutputStream()
            when (openReply.command) {
                CMD_OKAY -> {
                    while (true) {
                        val next = readMessage(input)
                        when (next.command) {
                            CMD_WRTE -> {
                                if (next.payload.isNotEmpty()) outBuf.write(next.payload)
                                writeMessage(output, CMD_OKAY, localId, next.arg0, ByteArray(0))
                            }
                            CMD_CLSE -> {
                                writeMessage(output, CMD_CLSE, localId, next.arg0, ByteArray(0))
                                break
                            }
                            else -> error("ADB shell 流异常指令 0x${next.command.toString(16)}")
                        }
                    }
                }
                CMD_CLSE -> {
                    writeMessage(output, CMD_CLSE, localId, openReply.arg0, ByteArray(0))
                }
                else -> error("ADB OPEN 失败，收到指令 0x${openReply.command.toString(16)}")
            }
            return outBuf.toString(Charsets.UTF_8.name()).trim()
        } finally {
            runCatching { tlsSocket?.close() }
            runCatching { plainSocket.close() }
        }
    }

    private fun writeMessage(
        out: DataOutputStream,
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray,
    ) {
        var checksum = 0
        for (b in payload) checksum += (b.toInt() and 0xFF)
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command)
            .putInt(arg0)
            .putInt(arg1)
            .putInt(payload.size)
            .putInt(checksum)
            .putInt(command xor -1)
            .array()
        out.write(header)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readMessage(input: DataInputStream): AdbMessage {
        val headerBytes = ByteArray(24)
        input.readFully(headerBytes)
        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val command = buf.getInt()
        val arg0 = buf.getInt()
        val arg1 = buf.getInt()
        val len = buf.getInt()
        buf.getInt() // checksum (TLS 已保证完整性)
        val magic = buf.getInt()
        check(magic == (command xor -1)) { "ADB 报文魔数校验失败" }
        check(len in 0..MAX_DATA) { "ADB 报文长度越界: $len" }
        val payload = ByteArray(len)
        if (len > 0) input.readFully(payload)
        return AdbMessage(command, arg0, arg1, payload)
    }
}
