package com.hxy.codeforge.netinspect

import com.hxy.codeforge.phone.PhoneToolRegistry
import com.hxy.codeforge.ui.chat.toolLabel
import com.hxy.codeforge.ui.isTrafficMention
import com.hxy.codeforge.ui.needsTrafficMcp
import com.hxy.codeforge.ui.requestsContinuousTrafficWatch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

/**
 * 内置只读网络流量分析纯 JVM 单元测试：
 * 覆盖 IPv4/UDP/TCP/ICMP 封包与校验和、MSS 协商、32 位序号环绕、DNS A 记录响应解析、
 * TLS ClientHello SNI 提取、明文 HTTP 脱敏、按应用/路径筛选与实时流事件、技能铺放与标签。
 */
class NetInspectTest {

    @Test
    fun ipv4UdpTcpMssAndIcmpRoundTripAndValidChecksums() {
        val src = byteArrayOf(10, 215.toByte(), 173.toByte(), 1)
        val dst = byteArrayOf(223.toByte(), 5, 5, 5)
        val payload = "hello-udp".toByteArray()
        val udpPkt = NetPacketParser.buildIpv4UdpPacket(src, 54321, dst, 53, payload)
        val ip = NetPacketParser.parseIpv4Header(udpPkt, udpPkt.size)!!
        assertEquals("10.215.173.1", ip.srcIp)
        assertEquals("223.5.5.5", ip.dstIp)
        assertEquals(NetPacketParser.PROTO_UDP, ip.protocol)
        // 验证 IPv4 头部校验和（重新计算整段 20 字节结果应为 0）
        assertEquals(0, NetPacketParser.internetChecksum(udpPkt, 0, 20))
        val udp = NetPacketParser.parseUdp(udpPkt, ip)!!
        assertEquals(54321, udp.srcPort)
        assertEquals(53, udp.dstPort)
        assertEquals(payload.size, udp.payloadLength)

        val tcpPayload = "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n".toByteArray()
        val tcpPkt = NetPacketParser.buildIpv4TcpPacket(
            srcIp = src,
            srcPort = 40000,
            dstIp = dst,
            dstPort = 80,
            seqNum = 1001L,
            ackNum = 2002L,
            flags = NetPacketParser.TCP_PSH or NetPacketParser.TCP_ACK,
            payload = tcpPayload,
        )
        val tcpIp = NetPacketParser.parseIpv4Header(tcpPkt, tcpPkt.size)!!
        assertEquals(0, NetPacketParser.internetChecksum(tcpPkt, 0, 20))
        val tcp = NetPacketParser.parseTcp(tcpPkt, tcpIp)!!
        assertEquals(40000, tcp.srcPort)
        assertEquals(80, tcp.dstPort)
        assertEquals(1001L, tcp.seqNum)
        assertEquals(2002L, tcp.ackNum)
        assertEquals(tcpPayload.size, tcp.payloadLength)
        assertEquals(
            0,
            NetPacketParser.transportChecksum(src, dst, NetPacketParser.PROTO_TCP, tcpPkt, 20, tcpPkt.size - 20),
        )

        // 验证带 MSS=1360 选项的 SYN-ACK（24 字节 TCP 头 + 有效校验和）
        val synAck = NetPacketParser.buildIpv4TcpPacket(
            srcIp = dst,
            srcPort = 443,
            dstIp = src,
            dstPort = 51000,
            seqNum = 5000L,
            ackNum = 101L,
            flags = NetPacketParser.TCP_SYN or NetPacketParser.TCP_ACK,
            mss = 1360,
        )
        assertEquals(44, synAck.size)
        val synIp = NetPacketParser.parseIpv4Header(synAck, synAck.size)!!
        assertEquals(0, NetPacketParser.internetChecksum(synAck, 0, 20))
        val synSeg = NetPacketParser.parseTcp(synAck, synIp)!!
        assertEquals(24, synSeg.headerLen)
        assertEquals(0x02, synAck[40].toInt() and 0xFF)
        assertEquals(0x04, synAck[41].toInt() and 0xFF)
        assertEquals(1360, ((synAck[42].toInt() and 0xFF) shl 8) or (synAck[43].toInt() and 0xFF))
        assertEquals(
            0,
            NetPacketParser.transportChecksum(dst, src, NetPacketParser.PROTO_TCP, synAck, 20, synAck.size - 20),
        )

        // 验证对 UDP:443 QUIC 回送的 ICMP Port Unreachable (Type=3, Code=3)
        val quicPkt = NetPacketParser.buildIpv4UdpPacket(src, 55555, dst, 443, ByteArray(16))
        val icmp = NetPacketParser.buildIpv4IcmpPortUnreachable(quicPkt, quicPkt.size, dst, src)
        val icmpIp = NetPacketParser.parseIpv4Header(icmp, icmp.size)!!
        assertEquals(NetPacketParser.PROTO_ICMP, icmpIp.protocol)
        assertEquals(0, NetPacketParser.internetChecksum(icmp, 0, 20))
        assertEquals(3, icmp[20].toInt() and 0xFF)
        assertEquals(3, icmp[21].toInt() and 0xFF)
        assertEquals(0, NetPacketParser.internetChecksum(icmp, 20, icmp.size - 20))

        // 验证 32 位 TCP 序号环绕差值
        assertEquals(10, NetPacketParser.seqDiff(5L, 0xFFFFFFFBL))
        assertEquals(-10, NetPacketParser.seqDiff(0xFFFFFFFBL, 5L))
    }

    @Test
    fun extractDnsQueryAndResponseARecords_parsesCompressedAnswer() {
        val baos = ByteArrayOutputStream()
        // 12-byte DNS header: QR=1 (response), QDCOUNT=1, ANCOUNT=1
        baos.write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte(), 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00))
        // QNAME: api.example.com (starts at offset 12)
        for (part in listOf("api", "example", "com")) {
            baos.write(part.length)
            baos.write(part.toByteArray(Charsets.US_ASCII))
        }
        baos.write(0)
        // QTYPE=A, QCLASS=IN
        baos.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        // Answer: compressed pointer 0xC0 0x0C, TYPE=1(A), CLASS=1(IN), TTL=60, RDLENGTH=4, RDATA=1.2.3.4
        baos.write(byteArrayOf(0xC0.toByte(), 0x0C, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x04, 1, 2, 3, 4))

        val pkt = baos.toByteArray()
        assertEquals("api.example.com", NetPacketParser.extractDnsQueryName(pkt, 0, pkt.size))
        val parsed = NetPacketParser.extractDnsResponseARecords(pkt, 0, pkt.size)
        assertNotNull(parsed)
        assertEquals("api.example.com", parsed!!.first)
        assertEquals(listOf("1.2.3.4"), parsed.second)
    }

    @Test
    fun extractTlsSni_parsesClientHelloServerName() {
        val host = "api.deepseek.com".toByteArray(Charsets.US_ASCII)
        val sniEntry = ByteArrayOutputStream().apply {
            write(0x00) // host_name
            write((host.size ushr 8) and 0xFF)
            write(host.size and 0xFF)
            write(host)
        }.toByteArray()
        val sniExtData = ByteArrayOutputStream().apply {
            write((sniEntry.size ushr 8) and 0xFF)
            write(sniEntry.size and 0xFF)
            write(sniEntry)
        }.toByteArray()
        val extBlock = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x00)) // ext_type = server_name
            write((sniExtData.size ushr 8) and 0xFF)
            write(sniExtData.size and 0xFF)
            write(sniExtData)
        }.toByteArray()
        val chBody = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x03, 0x03)) // TLS 1.2
            write(ByteArray(32)) // random
            write(0x00) // session_id_len = 0
            write(byteArrayOf(0x00, 0x02, 0x13, 0x01)) // cipher suites
            write(byteArrayOf(0x01, 0x00)) // compression methods
            write((extBlock.size ushr 8) and 0xFF)
            write(extBlock.size and 0xFF)
            write(extBlock)
        }.toByteArray()
        val handshake = ByteArrayOutputStream().apply {
            write(0x01) // ClientHello
            write((chBody.size ushr 16) and 0xFF)
            write((chBody.size ushr 8) and 0xFF)
            write(chBody.size and 0xFF)
            write(chBody)
        }.toByteArray()
        val record = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x16, 0x03, 0x01))
            write((handshake.size ushr 8) and 0xFF)
            write(handshake.size and 0xFF)
            write(handshake)
        }.toByteArray()

        assertEquals("api.deepseek.com", NetPacketParser.extractTlsSni(record, 0, record.size))
    }

    @Test
    fun plainHttpParser_redactsSensitiveHeadersAndQueryParams() {
        val raw = (
            "POST /v1/login?user=alice&token=secret123&api_key=sk-999 HTTP/1.1\r\n" +
                "Host: demo.local:80\r\n" +
                "Authorization: Bearer top-secret-jwt\r\n" +
                "Cookie: sid=xyz123\r\n" +
                "User-Agent: TestClient/1.0\r\n\r\n"
            ).toByteArray(Charsets.ISO_8859_1)
        val meta = NetPacketParser.extractPlainHttpRequest(raw, 0, raw.size)
        assertNotNull(meta)
        assertEquals("POST", meta!!.method)
        assertEquals("demo.local", meta.host)
        assertTrue(meta.path.contains("token=[REDACTED]"))
        assertTrue(meta.path.contains("api_key=[REDACTED]"))
        assertFalse(meta.path.contains("secret123"))
        assertFalse(meta.sanitizedHeaders.contains("top-secret-jwt"))
        assertFalse(meta.sanitizedHeaders.contains("xyz123"))
        assertTrue(meta.sanitizedHeaders.contains("Authorization: [REDACTED]"))
        assertTrue(meta.sanitizedHeaders.contains("Cookie: [REDACTED]"))

        val respBytes = "HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(502, NetPacketParser.extractPlainHttpStatus(respBytes, 0, respBytes.size))

        val anom = NetPacketParser.detectAnomaly("HTTP", 80, meta.path, 502, 5200L)
        assertTrue(anom.contains("HTTP 502"))
        assertTrue(anom.contains("明文 HTTP"))
        assertTrue(anom.contains("高延迟"))
    }

    @Test
    fun trafficStore_filtersByAppPathAndEmitsRealtimeFlowEvents() = runBlocking {
        NetTrafficStore.clear()
        val id1 = NetTrafficStore.beginFlow(
            protocol = "HTTP",
            srcIp = "10.0.0.1",
            srcPort = 50000,
            dstIp = "1.2.3.4",
            dstPort = 80,
            appPackage = "com.tencent.mm",
            appName = "微信",
            host = "pay.weixin.qq.com",
            bytesUp = 128,
        )
        NetTrafficStore.updateFlow(
            id = id1,
            httpMethod = "POST",
            httpPath = "/pay/order",
            httpStatus = 500,
            addDownBytes = 512,
            closed = true,
        )
        val nextEvent = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(2_000L) {
                NetTrafficStore.flowEvents.first { it.appName == "抖音" && it.host == "api.amemv.com" }
            }
        }
        val id2 = NetTrafficStore.beginFlow(
            protocol = "TLS",
            srcIp = "10.0.0.1",
            srcPort = 50001,
            dstIp = "5.6.7.8",
            dstPort = 443,
            appPackage = "com.ss.android.ugc.aweme",
            appName = "抖音",
            host = "api.amemv.com",
            bytesUp = 256,
        )
        val arrived = nextEvent.await()
        assertEquals(id2, arrived.id)

        val wechatPay = NetTrafficStore.listFlows(appQuery = "微 信", pathQuery = "/pay/")
        assertEquals(1, wechatPay.size)
        assertEquals(id1, wechatPay.first().id)

        val snapDir = Files.createTempDirectory("cf-net-snap").toFile()
        try {
            NetTrafficStore.persistRollingSnapshot(snapDir)
            val snapFile = File(snapDir, "net_captures/last_capture.json")
            assertTrue(snapFile.isFile)
            assertTrue(snapFile.readText().contains("pay.weixin.qq.com"))
        } finally {
            snapDir.deleteRecursively()
        }

        val douyinDomains = NetTrafficStore.aggregateByDomain(appQuery = "抖音")
        assertEquals(1, douyinDomains.size)
        assertEquals("api.amemv.com", douyinDomains.first().host)
        assertTrue("抖音" in douyinDomains.first().apps)

        val incremental = NetTrafficStore.listFlows(sinceFlowId = id1)
        assertEquals(1, incremental.size)
        assertEquals(id2, incremental.first().id)

        val prompt = NetTrafficStore.buildAiAnalysisPrompt()
        assertTrue(prompt.contains("pay.weixin.qq.com"))
        assertTrue(prompt.contains("微信"))

        val tmpWs = Files.createTempDirectory("cf-net-test").toFile()
        try {
            val exported = NetTrafficStore.exportToWorkspace(tmpWs).getOrThrow()
            assertTrue(exported.isFile)
            val txt = exported.readText()
            assertTrue(txt.contains("\"read_only\": true"))
            assertTrue(txt.contains("\"self_excluded\": true"))
            assertTrue(txt.contains("\"app_name\": \"微信\""))
        } finally {
            tmpWs.deleteRecursively()
        }

        assertEquals("读取脱敏流量列表", toolLabel("net_traffic_inspect", """{"action":"list_flows"}"""))
        assertEquals("汇总外联域名统计", toolLabel("net_traffic_inspect", """{"action":"domain_stats"}"""))
        assertEquals("启动流量捕获：微信", toolLabel("net_traffic_inspect", """{"action":"start_capture","app_name":"微信"}"""))
        assertEquals("申请并启动流量捕获", toolLabel("net_traffic_inspect", """{"action":"start_capture"}"""))
        assertEquals("停止流量分析 VPN", toolLabel("net_traffic_inspect", """{"action":"stop_capture"}"""))
        assertEquals("申请系统后台保活", toolLabel("net_traffic_inspect", """{"action":"request_keepalive"}"""))
        assertEquals("实时抓取 微信 流量", toolLabel("net_traffic_inspect", """{"action":"wait_flows","app_query":"微信"}"""))
        assertEquals("实时等待抓取流量", toolLabel("net_traffic_inspect", """{"action":"wait_flows"}"""))
        assertEquals("切换监测目标：抖音", toolLabel("net_traffic_inspect", """{"action":"set_target_apps","app_name":"抖音"}"""))

        // 验证热重启切换目标应用时 preserveWatch=true 不会误关持续监测
        NetTrafficStore.setRunning(true)
        NetTrafficStore.setContinuousWatch(true)
        NetTrafficStore.setRunning(false, preserveWatch = true)
        assertTrue(NetTrafficStore.state.value.continuousAiWatch)
        NetTrafficStore.setRunning(false, preserveWatch = false)
        assertFalse(NetTrafficStore.state.value.continuousAiWatch)
    }

    @Test
    fun trafficSkillDeployer_hasFlatFrontmatterAndAutoStartWorkflow() {
        val md = TrafficSkillDeployer.SKILL_MARKDOWN
        assertEquals("4", TrafficSkillDeployer.SKILL_VERSION)
        assertTrue(md.startsWith("---\n"))
        val fm = md.substringAfter("---\n").substringBefore("\n---")
        val lines = fm.lines()
        assertTrue(lines.any { it == "name: traffic" })
        assertTrue(lines.any { it.startsWith("display_name: ") })
        assertTrue(lines.any { it.startsWith("triggers: ") && it.contains("@流量分析") })
        assertTrue(lines.all { !it.endsWith("|") && !it.endsWith(">") })
        assertTrue(md.contains("traffic.net_traffic_inspect"))
        assertFalse(md.contains("phone.net_traffic_inspect"))
        assertTrue(md.contains("start_capture"))
        assertTrue(md.contains("stop_capture"))
        assertTrue(md.contains("request_keepalive"))
        assertTrue(md.contains("append=true"))

        val ws = Files.createTempDirectory("cf-traffic-skill").toFile()
        try {
            TrafficSkillDeployer.sync(ws.absolutePath, true)
            val skillFile = File(ws, ".codeforge/skills/traffic/SKILL.md")
            assertTrue(skillFile.isFile)
            assertTrue(skillFile.readText().contains("traffic.net_traffic_inspect"))
        } finally {
            ws.deleteRecursively()
        }

        val toolDef = PhoneToolRegistry.find("net_traffic_inspect")
        assertNotNull(toolDef)
        val schemaText = toolDef!!.schema.toString()
        assertTrue(schemaText.contains("start_capture"))
        assertTrue(schemaText.contains("stop_capture"))
        assertTrue(schemaText.contains("request_keepalive"))
        assertTrue(schemaText.contains("auto_start"))
        assertTrue(schemaText.contains("continuous_watch"))
        assertTrue(schemaText.contains("append"))
        val trafficOnly = PhoneToolRegistry.toTrafficMcpToolsListJson()
        assertEquals(1, trafficOnly.length())
        assertEquals("net_traffic_inspect", trafficOnly.getJSONObject(0).getString("name"))

        assertTrue(isTrafficMention("@流量分析 帮我持续监测微信"))
        assertTrue(needsTrafficMcp("帮我抓包分析抖音接口"))
        assertTrue(requestsContinuousTrafficWatch("@traffic 监控QQ音乐"))
        assertTrue(requestsContinuousTrafficWatch("@流量分析 持续监测抖音接口"))
        assertTrue(requestsContinuousTrafficWatch("@traffic:watch"))
        assertFalse(requestsContinuousTrafficWatch("@traffic 看一下历史统计"))
    }

    @Test
    fun netTrafficStore_tracksUserWantRunningAndSharedAutoAnalyzeCursor() {
        NetTrafficStore.setUserWantRunning(true)
        assertTrue(NetTrafficStore.isUserWantRunning())
        NetTrafficStore.setUserWantRunning(false)
        assertFalse(NetTrafficStore.isUserWantRunning())

        NetTrafficStore.lastAutoAnalyzedFlowId.set(10L)
        assertTrue(NetTrafficStore.lastAutoAnalyzedFlowId.compareAndSet(10L, 25L))
        assertFalse(NetTrafficStore.lastAutoAnalyzedFlowId.compareAndSet(10L, 30L))
        assertEquals(25L, NetTrafficStore.lastAutoAnalyzedFlowId.get())
    }
}
