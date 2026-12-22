package com.hxy.codeforge.netinspect

import java.util.concurrent.atomic.AtomicInteger

/**
 * 纯 Kotlin 零依赖网络报文解析、只读元数据提取、敏感凭据脱敏与异常规则检测（可纯 JVM 单测）。
 */
object NetPacketParser {

    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    private val ipIdGen = AtomicInteger(1)

    /** 32 位 TCP 序号环绕安全差值：返回 (a - b) 的有符号 32 位整数。 */
    fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    data class Ipv4Header(
        val ihlBytes: Int,
        val totalLength: Int,
        val protocol: Int,
        val srcIpBytes: ByteArray,
        val dstIpBytes: ByteArray,
    ) {
        val srcIp: String get() = formatIpv4(srcIpBytes)
        val dstIp: String get() = formatIpv4(dstIpBytes)
    }

    data class TcpSegment(
        val srcPort: Int,
        val dstPort: Int,
        val seqNum: Long,
        val ackNum: Long,
        val headerLen: Int,
        val flags: Int,
        val windowSize: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    data class UdpDatagram(
        val srcPort: Int,
        val dstPort: Int,
        val payloadOffset: Int,
        val payloadLength: Int,
    )

    data class HttpRequestMeta(
        val method: String,
        val path: String,
        val host: String,
        val sanitizedHeaders: String,
    )

    fun formatIpv4(b: ByteArray, offset: Int = 0): String =
        "${b[offset].toInt() and 0xFF}.${b[offset + 1].toInt() and 0xFF}.${b[offset + 2].toInt() and 0xFF}.${b[offset + 3].toInt() and 0xFF}"

    fun parseIpv4Header(buf: ByteArray, length: Int): Ipv4Header? {
        if (length < 20) return null
        val ver = (buf[0].toInt() ushr 4) and 0x0F
        if (ver != 4) return null
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return null
        val totalLen = (((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)).coerceAtMost(length)
        if (totalLen < ihl) return null
        val proto = buf[9].toInt() and 0xFF
        val src = buf.copyOfRange(12, 16)
        val dst = buf.copyOfRange(16, 20)
        return Ipv4Header(ihl, totalLen, proto, src, dst)
    }

    fun parseUdp(buf: ByteArray, ip: Ipv4Header): UdpDatagram? {
        val off = ip.ihlBytes
        if (ip.totalLength < off + 8) return null
        val srcPort = u16(buf, off)
        val dstPort = u16(buf, off + 2)
        val udpLen = u16(buf, off + 4).coerceAtMost(ip.totalLength - off)
        if (udpLen < 8) return null
        return UdpDatagram(srcPort, dstPort, off + 8, udpLen - 8)
    }

    fun parseTcp(buf: ByteArray, ip: Ipv4Header): TcpSegment? {
        val off = ip.ihlBytes
        if (ip.totalLength < off + 20) return null
        val srcPort = u16(buf, off)
        val dstPort = u16(buf, off + 2)
        val seq = u32(buf, off + 4)
        val ack = u32(buf, off + 8)
        val dataOff = ((buf[off + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOff < 20 || off + dataOff > ip.totalLength) return null
        val flags = buf[off + 13].toInt() and 0x3F
        val win = u16(buf, off + 14)
        val payOff = off + dataOff
        val payLen = (ip.totalLength - payOff).coerceAtLeast(0)
        return TcpSegment(srcPort, dstPort, seq, ack, dataOff, flags, win, payOff, payLen)
    }

    /** 从 UDP DNS 查询报文（标准 RFC 1035）被动提取首个查询域名。 */
    fun extractDnsQueryName(buf: ByteArray, offset: Int, length: Int): String? {
        if (length < 13) return null
        val qdCount = u16(buf, offset + 4)
        if (qdCount <= 0) return null
        var idx = offset + 12
        val end = offset + length
        val labels = ArrayList<String>()
        var guard = 0
        while (idx < end && guard++ < 64) {
            val len = buf[idx].toInt() and 0xFF
            if (len == 0) break
            if ((len and 0xC0) != 0) break // 压缩指针在 Question 区不应出现
            idx++
            if (idx + len > end) return null
            labels.add(String(buf, idx, len, Charsets.US_ASCII))
            idx += len
        }
        return labels.takeIf { it.isNotEmpty() }?.joinToString(".")?.lowercase()
    }

    /**
     * 从 DNS 响应报文的 Answer 区被动提取所有 IPv4 `A` 记录（TYPE=1, RDLENGTH=4），
     * 用于提前建立 `IP -> 域名` 缓存，让 TCP/TLS 流在首包前就能显示准确域名。
     */
    fun extractDnsResponseARecords(buf: ByteArray, offset: Int, length: Int): Pair<String, List<String>>? {
        if (length < 12) return null
        val end = offset + length
        val flags = u16(buf, offset + 2)
        if ((flags and 0x8000) == 0) return null // 非响应包
        val qdCount = u16(buf, offset + 4)
        val anCount = u16(buf, offset + 6)
        if (qdCount <= 0 || anCount <= 0) return null

        val qName = extractDnsQueryName(buf, offset, length).orEmpty()
        var pos = offset + 12

        fun skipDnsName(start: Int): Int {
            var p = start
            var guard = 0
            while (p < end && guard++ < 64) {
                val len = buf[p].toInt() and 0xFF
                if (len == 0) return p + 1
                if ((len and 0xC0) == 0xC0) return if (p + 2 <= end) p + 2 else -1
                p += 1 + len
            }
            return -1
        }

        // 跳过 Question 区
        for (i in 0 until qdCount) {
            pos = skipDnsName(pos)
            if (pos < 0 || pos + 4 > end) return null
            pos += 4 // QTYPE + QCLASS
        }

        // 遍历 Answer 区提取 IPv4 A 记录
        val ips = ArrayList<String>(anCount.coerceAtMost(16))
        for (i in 0 until anCount.coerceAtMost(32)) {
            pos = skipDnsName(pos)
            if (pos < 0 || pos + 10 > end) break
            val rrType = u16(buf, pos)
            val rdLen = u16(buf, pos + 8)
            pos += 10
            if (pos + rdLen > end) break
            if (rrType == 1 && rdLen == 4) {
                ips.add(formatIpv4(buf, pos))
            }
            pos += rdLen
        }
        return if (qName.isNotEmpty() && ips.isNotEmpty()) qName to ips else null
    }

    /** 从明文 TLS ClientHello 握手报文被动提取 SNI（Server Name Indication）域名，不解密任何加密载荷。 */
    fun extractTlsSni(buf: ByteArray, offset: Int, length: Int): String? {
        if (length < 43) return null
        val end = offset + length
        // TLS Record: ContentType=0x16 (Handshake), Version=0x03 0x00..0x04
        if ((buf[offset].toInt() and 0xFF) != 0x16) return null
        if ((buf[offset + 1].toInt() and 0xFF) != 0x03) return null
        var pos = offset + 5
        if (pos + 4 > end) return null
        // HandshakeType=0x01 (ClientHello)
        if ((buf[pos].toInt() and 0xFF) != 0x01) return null
        pos += 4 // type(1) + length(3)
        pos += 2 + 32 // client_version(2) + random(32)
        if (pos >= end) return null
        // Session ID
        val sessionIdLen = buf[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > end) return null
        // Cipher Suites
        val cipherLen = u16(buf, pos)
        pos += 2 + cipherLen
        if (pos >= end) return null
        // Compression Methods
        val compLen = buf[pos].toInt() and 0xFF
        pos += 1 + compLen
        if (pos + 2 > end) return null
        // Extensions
        val extTotalLen = u16(buf, pos)
        pos += 2
        val extEnd = (pos + extTotalLen).coerceAtMost(end)
        while (pos + 4 <= extEnd) {
            val extType = u16(buf, pos)
            val extLen = u16(buf, pos + 2)
            pos += 4
            if (pos + extLen > extEnd) break
            if (extType == 0x0000 && extLen >= 5) { // server_name extension
                val listLen = u16(buf, pos)
                var p = pos + 2
                val listEnd = (p + listLen).coerceAtMost(pos + extLen)
                while (p + 3 <= listEnd) {
                    val nameType = buf[p].toInt() and 0xFF
                    val nameLen = u16(buf, p + 1)
                    p += 3
                    if (p + nameLen > listEnd) break
                    if (nameType == 0 && nameLen > 0) {
                        return String(buf, p, nameLen, Charsets.US_ASCII).trim().lowercase()
                    }
                    p += nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    private val HTTP_METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")
    private val SENSITIVE_HEADER_KEYS = setOf(
        "authorization", "proxy-authorization", "cookie", "set-cookie",
        "x-api-key", "api-key", "x-auth-token", "x-access-token", "x-csrf-token",
    )
    private val SENSITIVE_QUERY_REGEX = Regex(
        """(?i)([?&](?:token|access_token|auth|key|api_key|apikey|secret|password|passwd|pwd|session|sid|cookie)=)([^&\s]+)""",
    )

    /** 识别明文 HTTP 请求头，并强制脱敏敏感 Header 与 Query 凭据。 */
    fun extractPlainHttpRequest(buf: ByteArray, offset: Int, length: Int): HttpRequestMeta? {
        if (length < 14) return null
        val previewLen = length.coerceAtMost(2048)
        val text = String(buf, offset, previewLen, Charsets.ISO_8859_1)
        val lines = text.split("\r\n", "\n")
        val first = lines.firstOrNull()?.trim().orEmpty()
        val parts = first.split(' ')
        if (parts.size < 3 || parts[0] !in HTTP_METHODS || !parts[2].startsWith("HTTP/")) {
            return null
        }
        val method = parts[0]
        val safePath = sanitizeUrlPath(parts[1]).take(160)
        var host = ""
        val keptHeaders = ArrayList<String>()
        for (i in 1 until lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val k = line.substring(0, colon).trim()
            val v = line.substring(colon + 1).trim()
            val kl = k.lowercase()
            if (kl == "host") host = v.substringBefore(':').lowercase()
            val masked = if (kl in SENSITIVE_HEADER_KEYS || kl.contains("token") || kl.contains("secret") || kl.contains("auth")) {
                "[REDACTED]"
            } else {
                v.take(96)
            }
            if (keptHeaders.size < 10) {
                keptHeaders.add("$k: $masked")
            }
        }
        return HttpRequestMeta(
            method = method,
            path = safePath,
            host = host,
            sanitizedHeaders = keptHeaders.joinToString("\n"),
        )
    }

    /** 识别明文 HTTP 响应状态码（如 `HTTP/1.1 200 OK` → `200`）。 */
    fun extractPlainHttpStatus(buf: ByteArray, offset: Int, length: Int): Int {
        if (length < 12) return 0
        val head = String(buf, offset, length.coerceAtMost(24), Charsets.ISO_8859_1)
        if (!head.startsWith("HTTP/")) return 0
        val parts = head.split(' ')
        if (parts.size < 2) return 0
        return parts[1].trim().toIntOrNull()?.takeIf { it in 100..599 } ?: 0
    }

    fun sanitizeUrlPath(rawPath: String): String =
        SENSITIVE_QUERY_REGEX.replace(rawPath) { m -> "${m.groupValues[1]}[REDACTED]" }

    /** 本地毫秒级只读异常规则检测（零 Token）。 */
    fun detectAnomaly(
        protocol: String,
        dstPort: Int,
        httpPath: String,
        httpStatus: Int,
        durationMs: Long,
    ): String {
        val reasons = ArrayList<String>(3)
        if (httpStatus in 500..599) {
            reasons.add("服务端错误 HTTP $httpStatus")
        } else if (httpStatus in 400..499) {
            reasons.add("客户端错误 HTTP $httpStatus")
        }
        if (protocol == "HTTP" && dstPort == 80 &&
            Regex("(?i)(login|auth|signin|token|pay|order|password|user)").containsMatchIn(httpPath)
        ) {
            reasons.add("疑似明文 HTTP 传输敏感接口")
        }
        if (durationMs >= 4_000L) {
            reasons.add("高延迟 (${durationMs}ms)")
        }
        return reasons.joinToString("；")
    }

    // IPv4 / UDP / TCP 封包与校验和构造（用于 VpnService TUN 透明回写）

    fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        payload: ByteArray,
        payloadLen: Int = payload.size,
    ): ByteArray {
        val udpLen = 8 + payloadLen
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)
        writeIpv4Header(pkt, totalLen, PROTO_UDP, srcIp, dstIp)
        put16(pkt, 20, srcPort)
        put16(pkt, 22, dstPort)
        put16(pkt, 24, udpLen)
        put16(pkt, 26, 0)
        System.arraycopy(payload, 0, pkt, 28, payloadLen)
        val udpCsum = transportChecksum(srcIp, dstIp, PROTO_UDP, pkt, 20, udpLen)
        put16(pkt, 26, if (udpCsum == 0) 0xFFFF else udpCsum)
        return pkt
    }

    fun buildIpv4TcpPacket(
        srcIp: ByteArray,
        srcPort: Int,
        dstIp: ByteArray,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int = 65535,
        payload: ByteArray = ByteArray(0),
        payloadLen: Int = payload.size,
        mss: Int = 0,
    ): ByteArray {
        val hasMss = mss > 0 && (flags and TCP_SYN) != 0
        val tcpHeaderLen = if (hasMss) 24 else 20
        val tcpLen = tcpHeaderLen + payloadLen
        val totalLen = 20 + tcpLen
        val pkt = ByteArray(totalLen)
        writeIpv4Header(pkt, totalLen, PROTO_TCP, srcIp, dstIp)
        put16(pkt, 20, srcPort)
        put16(pkt, 22, dstPort)
        put32(pkt, 24, seqNum)
        put32(pkt, 28, ackNum)
        pkt[32] = ((tcpHeaderLen / 4) shl 4).toByte()
        pkt[33] = (flags and 0x3F).toByte()
        put16(pkt, 34, windowSize.coerceIn(0, 65535))
        put16(pkt, 36, 0) // checksum placeholder
        put16(pkt, 38, 0) // urgent pointer
        if (hasMss) {
            // RFC 793 MSS 选项（不附带 Window Scale，使对端按 RFC 7323 禁用窗口缩放，windowSize 精确为字节）
            pkt[40] = 0x02.toByte()
            pkt[41] = 0x04.toByte()
            put16(pkt, 42, mss.coerceIn(536, 1460))
        }
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, pkt, 20 + tcpHeaderLen, payloadLen)
        }
        val tcpCsum = transportChecksum(srcIp, dstIp, PROTO_TCP, pkt, 20, tcpLen)
        put16(pkt, 36, tcpCsum)
        return pkt
    }

    /**
     * 构造 RFC 792 ICMP Destination Unreachable (Type=3, Code=3 Port Unreachable)。
     * 用于对 UDP:443（QUIC/HTTP3）即时返回端口不可达，促使 Chrome/OkHttp/Cronet 毫秒级平滑回落到 TCP HTTPS，
     * 既避免 QUIC 假死断网，又能完整观测 TLS SNI。
     */
    fun buildIpv4IcmpPortUnreachable(
        origPacket: ByteArray,
        origLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
    ): ByteArray {
        val origIhl = if (origLen >= 20) ((origPacket[0].toInt() and 0x0F) * 4).coerceIn(20, origLen) else 20
        val quoteLen = (origIhl + 8).coerceAtMost(origLen)
        val icmpLen = 8 + quoteLen
        val totalLen = 20 + icmpLen
        val pkt = ByteArray(totalLen)
        writeIpv4Header(pkt, totalLen, PROTO_ICMP, srcIp, dstIp)
        pkt[20] = 3.toByte() // Type 3: Destination Unreachable
        pkt[21] = 3.toByte() // Code 3: Port Unreachable
        put16(pkt, 22, 0) // checksum placeholder
        put32(pkt, 24, 0L) // unused
        if (quoteLen > 0) {
            System.arraycopy(origPacket, 0, pkt, 28, quoteLen)
        }
        put16(pkt, 22, internetChecksum(pkt, 20, icmpLen))
        return pkt
    }

    private fun writeIpv4Header(pkt: ByteArray, totalLen: Int, proto: Int, srcIp: ByteArray, dstIp: ByteArray) {
        pkt[0] = 0x45.toByte() // IPv4, IHL=5
        pkt[1] = 0
        put16(pkt, 2, totalLen)
        put16(pkt, 4, ipIdGen.getAndIncrement() and 0xFFFF)
        put16(pkt, 6, 0x4000) // Don't Fragment
        pkt[8] = 64.toByte() // TTL
        pkt[9] = proto.toByte()
        put16(pkt, 10, 0)
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        put16(pkt, 10, internetChecksum(pkt, 0, 20))
    }

    internal fun internetChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    internal fun transportChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        proto: Int,
        buf: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        var sum = 0L
        // IPv4 pseudo-header
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += (proto and 0xFF).toLong()
        sum += (length and 0xFFFF).toLong()

        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun u16(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun u32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    private fun put16(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 1] = (value and 0xFF).toByte()
    }

    private fun put32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }
}
