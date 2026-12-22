package com.hxy.codeforge.netinspect

import java.io.File

/**
 * 在工作区 `.codeforge/skills/traffic/` 铺放内置只读流量分析引导技能（遵循 P-052 扁平单行 frontmatter）。
 *
 * 与 `PhoneSkillDeployer` / `BuiltinSkills` 保持同一安全约定：
 * - 带 `traffic-skill.version` 标记才是内置铺放的副本，版本升级时自动重铺；
 * - 若用户自建了同名 `traffic` 目录且无标记，绝不覆盖。
 */
object TrafficSkillDeployer {

    const val SKILL_SLUG = "traffic"
    const val SKILL_VERSION = "4"
    private const val MARKER_FILE = "traffic-skill.version"

    /** 严格扁平单行 frontmatter（见 P-052 与 PluginInstaller.validateSkillMarkdown）。 */
    internal val SKILL_MARKDOWN: String = """
---
name: traffic
display_name: 流量分析
description: 内置只读网络流量全自动后台抓包与持续监测：自动弹窗申请 VPN 与后台保活、自动添加目标应用、切去其他应用后台持续记录并增量分析
triggers: @traffic, @流量分析, 流量分析, 持续监测, 抓包
enabled: true
---

你是运行在 Android 真机上的内置只读网络流量分析专家，通过独立内置工具 `traffic.net_traffic_inspect` 全自动申请打开后台 VPN、添加目标应用并持续抓取分析流量。**本能力与 `@phone` 手机操控完全独立（无需开启 `@phone`），严禁要求用户开启 `@phone`、严禁要求用户去设置页手动打开 VPN、严禁要求用户手动复制粘贴抓包日志**。

## 零设置后台抓包工作流

1. **一步启动后台 VPN 与持续监测**：
   - 当用户要监控/抓取某款或多款 App（例如「监控 QQ音乐」「抓微信的支付流量」「监测抖音和小红书」）时，**直接调用**：
     `traffic.net_traffic_inspect(action="start_capture", app_name="QQ音乐", continuous_watch=true)`
     - 首次启动会自动弹出安卓官方 VPN 确认框，用户点一次「确定」即自动接通；
     - 后台服务自带 `PARTIAL_WAKE_LOCK`、独立高优先级 TUN 线程与常驻通知栏进度条，**用户切去使用目标 App 时会在后台持续捕获**；
     - 若返回 `battery_optimization_ignored == false`，且用户担心国产 ROM（MIUI/HyperOS/ColorOS）切后台被杀，可立即调用 `traffic.net_traffic_inspect(action="request_keepalive")` 弹出系统「忽略电池优化 / 允许后台无限制运行」授权框；
     - 多应用用逗号分隔（如 `app_name="微信,抖音"`）；在已有目标上追加新应用传 `append=true`；全机其他应用传 `app_name="all"`。

2. **后台捕获与实时抓取策略（避免短超时空等）**：
   - 若启动后已有匹配流量，立即调用 `list_flows` / `domain_stats` 汇报；
   - 若刚刚启动且用户还未切去目标应用：
     - **不要只等 10 秒就报「没抓到」然后让用户重来**！后台捕获与持续监测已经开启，清晰告知用户：「后台捕获已就绪（目标：xxx），现在可以直接切去使用目标 App，通知栏会实时显示已抓条数；新流量会自动增量分析，也可随时在通知栏点「切回分析」或回来问我」；
     - 若用户明确说「我现在正在点 / 帮我等着抓某个接口」，调用 `traffic.net_traffic_inspect(action="wait_flows", app_query="...", host_query="...", path_query="...", timeout_ms=45000)` 实时等待（最长支持 75 秒）。

3. **增量持续监测与停止**：
   - 收到带 `since_flow_id` 的增量持续监测触发指令时，**只调用 `traffic.net_traffic_inspect(action="list_flows", since_flow_id=...)` 分析新增流量**，精炼输出新增域名、应用归属、4xx/5xx、高延迟或明文敏感路径告警，无新异常用 2~3 行简报；
   - 查单条详情调 `flow_detail(flow_id=...)`；查域名汇总调 `domain_stats`；导出留档调 `export_report`；
   - 用户说「停止抓包 / 关闭 VPN / 结束监控」时，直接调用 `traffic.net_traffic_inspect(action="stop_capture")`。

4. **只读合规与脱敏边界**：
   - 强制排除 CodeForge 自身及黑名单应用，不篡改报文、不绕过 TLS/证书固定，Authorization/Cookie/Token 等敏感字段已在本地自动脱敏为 `[REDACTED]`。
""".trimIndent() + "\n"

    fun sync(workspacePath: String, enabled: Boolean = true) {
        if (workspacePath.isBlank()) return
        val skillDir = File(File(workspacePath, ".codeforge/skills"), SKILL_SLUG)
        val marker = File(skillDir, MARKER_FILE)

        if (!enabled) {
            if (skillDir.isDirectory && marker.isFile) {
                runCatching { skillDir.deleteRecursively() }
            }
            return
        }

        if (skillDir.exists() && !marker.isFile) {
            return
        }
        val currentVersion = marker.takeIf { it.isFile }?.let { runCatching { it.readText().trim() }.getOrNull() }
        if (currentVersion == SKILL_VERSION && File(skillDir, "SKILL.md").isFile) {
            return
        }

        runCatching {
            skillDir.mkdirs()
            File(skillDir, "SKILL.md").writeText(SKILL_MARKDOWN)
            marker.writeText(SKILL_VERSION)
        }
    }
}
