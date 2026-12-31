package com.jixiexiaoge.drivingassist.bydprobe

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * 通用 protobuf wire-format 解码器（不依赖 .proto）。
 * 用于把 SOME/IP topic 的原始 payload 转成可读 JSON 供 8888 看板展示。
 */
internal object BydPbDecoder {

    fun decode(buf: ByteArray?): JSONObject {
        val out = JSONObject()
        if (buf == null || buf.isEmpty()) return out
        runCatching { parse(buf, 0, buf.size, out, 0) }
        return out
    }

    fun hex(buf: ByteArray?): String {
        if (buf == null || buf.isEmpty()) return ""
        val sb = StringBuilder(buf.size * 2)
        for (b in buf) {
            sb.append(String.format("%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    private fun parse(b: ByteArray, start: Int, end: Int, out: JSONObject, depth: Int) {
        if (depth > 5) return
        var i = start
        while (i < end) {
            val key = try {
                varint(b, i, end)
            } catch (_: Exception) {
                return
            }
            i += varintLen(b, i)
            val field = (key ushr 3).toInt()
            val wire = (key and 7L).toInt()
            if (field <= 0 || field > 200) return

            when (wire) {
                0 -> {
                    val v = try {
                        varint(b, i, end)
                    } catch (_: Exception) {
                        return
                    }
                    i += varintLen(b, i)
                    put(out, field, v)
                }
                2 -> {
                    val len = try {
                        varint(b, i, end)
                    } catch (_: Exception) {
                        return
                    }
                    i += varintLen(b, i)
                    if (len < 0 || i + len > end) return
                    val raw = ByteArray(len.toInt())
                    System.arraycopy(b, i, raw, 0, raw.size)
                    i += raw.size
                    put(out, field, decodeLenDelimited(raw, depth))
                }
                1 -> {
                    if (i + 8 > end) return
                    var bits = 0L
                    for (j in 0 until 8) {
                        bits = bits or ((b[i + j].toLong() and 0xffL) shl (8 * j))
                    }
                    val o = JSONObject()
                    runCatching {
                        o.put("double", Double.fromBits(bits))
                        o.put("hex", hex(b.copyOfRange(i, i + 8)))
                    }
                    put(out, field, o)
                    i += 8
                }
                5 -> {
                    if (i + 4 > end) return
                    var bits = 0
                    for (j in 0 until 4) {
                        bits = bits or ((b[i + j].toInt() and 0xff) shl (8 * j))
                    }
                    val o = JSONObject()
                    runCatching {
                        o.put("float", Float.fromBits(bits))
                        o.put("hex", hex(b.copyOfRange(i, i + 4)))
                    }
                    put(out, field, o)
                    i += 4
                }
                else -> return
            }
        }
    }

    private fun decodeLenDelimited(raw: ByteArray, depth: Int): Any {
        val str = runCatching {
            val dec = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(raw)).toString()
        }.getOrNull()
        if (!str.isNullOrEmpty() && isPrintable(str)) {
            return str
        }
        val nested = JSONObject()
        parse(raw, 0, raw.size, nested, depth + 1)
        if (nested.length() > 0) return nested
        return hex(raw)
    }

    private fun isPrintable(s: String): Boolean {
        for (i in s.indices) {
            val c = s[i]
            if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') return false
        }
        return true
    }

    private fun put(out: JSONObject, field: Int, value: Any) {
        val k = field.toString()
        if (out.has(k)) {
            val old = out.opt(k)
            if (old is JSONArray) {
                old.put(value)
            } else {
                out.put(k, JSONArray().apply {
                    put(old)
                    put(value)
                })
            }
        } else {
            out.put(k, value)
        }
    }

    private fun varint(b: ByteArray, start: Int, end: Int): Long {
        var res = 0L
        var shift = 0
        var i = start
        while (i < end && shift <= 63) {
            val byteVal = b[i].toInt() and 0xff
            res = res or ((byteVal and 0x7f).toLong() shl shift)
            if ((byteVal and 0x80) == 0) return res
            shift += 7
            i++
        }
        throw IllegalArgumentException("bad varint")
    }

    private fun varintLen(b: ByteArray, start: Int): Int {
        var i = start
        while (i < b.size && (b[i].toInt() and 0x80) != 0) i++
        return (i - start) + 1
    }
}
