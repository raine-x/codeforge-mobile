package com.hxy.codeforge.ui.chat

import com.hxy.codeforge.ui.common.tr
import com.hxy.codeforge.ui.common.trf

/**
 * 生成工具卡片展示文案（中文动作短语 + 目标摘要，不直接向用户暴露原始工具 ID）。
 * 采用最小正则解析参数 JSON，保持纯 JVM 可测而不依赖 `org.json` stub。
 */
fun toolLabel(name: String?, input: String?): String {
    val raw = name.orEmpty()
    // 插件工具形如「插件名.工具名」（如 parallel_search.web_search），按去前缀的本名匹配，
    // 否则默认分支会把生硬的限定名摊给用户。
    var local = if (raw.contains('.')) raw.substringAfter('.') else raw
    // 同族工具用前缀匹配：Exa 给的是 web_search_exa / web_fetch_exa
    when {
        local.startsWith("web_search") -> local = "web_search"
        local.startsWith("web_fetch") -> local = "web_fetch"
    }

    val body = input.orEmpty()
    val arg = jsonString(body, "path").orEmpty()
        .ifEmpty { jsonString(body, "command").orEmpty() }
        // 测试模型的工具 schema 用 cmd（{tool:"run", cmd:"..."}）
        .ifEmpty { jsonString(body, "cmd").orEmpty() }

    // 只取路径最后一段，避免长路径把卡片撑宽；完整参数仍能在展开区看到
    val base = arg.trimEnd('/', '\\').split('/', '\\').lastOrNull().orEmpty().ifEmpty { arg }
    val named = if (base.length > 60) base.take(60) + "…" else base
    val shown = if (arg.length > 80) arg.take(80) + "…" else arg

    return when (local) {
        "read_file" -> if (named.isNotEmpty()) trf("读取了文件 {0}", named) else tr("读取了文件")
        "list_dir" -> tr("查看项目")
        "search_files" -> tr("搜索项目")
        "find_files" -> tr("按名称查找文件")
        "write_file" -> if (named.isNotEmpty()) trf("创建 {0}", named) else tr("创建了文件")
        "edit_file" -> if (named.isNotEmpty()) trf("编辑 {0}", named) else tr("编辑了文件")
        "delete_file" -> if (named.isNotEmpty()) trf("删除了文件 {0}", named) else tr("删除了文件")
        "run_command", "run" -> if (shown.isNotEmpty()) trf("运行 {0}", shown) else tr("运行了命令")

        // 后台任务三件套：与网页端同一张表（跨端契约 display-parity.json）
        "run_background" -> {
            val cmd = jsonString(body, "command").orEmpty().trim()
            val sliced = if (cmd.length > 80) cmd.take(80) + "…" else cmd
            if (sliced.isNotEmpty()) tr("在后台启动") + " $sliced" else tr("在后台启动任务")
        }

        "list_background" -> tr("查看后台任务列表")

        "kill_background" -> {
            val id = jsonString(body, "id").orEmpty().trim()
            if (id.isNotEmpty()) tr("取消了后台任务") + " $id" else tr("取消了后台任务")
        }

        // 读回被外置的工具输出：卡片上直接带出 id 与行区间，
        // 用户能对上「哪次大输出被读了第几行」，而不只是一句「读了东西」。
        "tool_result_read" -> {
            val id = jsonString(body, "id").orEmpty()
            val startLine = jsonNumber(body, "start_line")
            val endLine = jsonNumber(body, "end_line")
            var label = tr("读取外置输出")
            if (id.isNotEmpty()) label += " $id"
            if (startLine > 0) {
                label += " " + if (endLine > 0) {
                    trf("第 {0}–{1} 行", startLine, endLine)
                } else {
                    trf("第 {0} 行", startLine)
                }
            }
            label
        }

        // 技能包里的参考文档：技能名与路径一起给出，用户才知道读到的是哪份材料
        "skill_read_resource" -> {
            val skill = jsonString(body, "skill").orEmpty()
            val path = jsonString(body, "path").orEmpty()
            val target = listOf(skill, path).filter { it.isNotEmpty() }.joinToString(" / ")
            if (target.isNotEmpty()) tr("读取技能参考文档") + " $target" else tr("读取技能参考文档")
        }
        "read" -> if (named.isNotEmpty()) trf("读取了文件 {0}", named) else tr("读取了文件")
        "write" -> if (named.isNotEmpty()) trf("创建 {0}", named) else tr("创建了文件")
        "edit_image" -> {
            val firstOp = jsonString(body, "op").orEmpty().lowercase()
            val action = when (firstOp) {
                "info" -> tr("读取图片信息")
                "selective" -> tr("局部控制点划区调色")
                "region_grade" -> tr("蒙版划区调色")
                "tune" -> tr("全局光影调色")
                "hsl" -> tr("HSL 分区调色")
                "curves" -> tr("曲线影调塑形")
                "details" -> tr("细节结构与锐化")
                "vignette" -> tr("调整暗角")
                "filter" -> tr("应用滤镜预设")
                "crop" -> tr("裁剪图片")
                "resize" -> tr("缩放图片")
                "rotate" -> tr("旋转图片")
                "blur" -> tr("模糊处理")
                "mosaic" -> tr("打码处理")
                else -> null
            }
            if (action != null) {
                if (named.isNotEmpty()) "$action $named" else action
            } else {
                // op 缺失时沿用插件名口径（与网页端一致）：只说「精修图片」用户并不知道是哪个插件
                if (named.isNotEmpty()) trf("使用插件 图片编辑：{0}", named) else tr("使用插件 图片编辑")
            }
        }
        "save_memory" -> tr("保存了记忆")
        "todo_write" -> tr("更新了任务清单")

        "web_fetch" -> {
            // 内置用 {url}；远程 MCP（Parallel）用 {urls:[…]}，两者都取首个地址
            val u = jsonString(body, "url").orEmpty()
                .ifEmpty { firstArrayString(body, "urls").orEmpty() }
            val sliced = if (u.length > 80) u.take(80) + "…" else u
            if (sliced.isNotEmpty()) trf("读取了网页 {0}", sliced) else tr("读取了网页")
        }

        "web_search" -> {
            // 内置用 {query}；Parallel 用 {objective, search_queries}
            val q = jsonString(body, "query").orEmpty()
                .ifEmpty { jsonString(body, "objective").orEmpty() }
                .ifEmpty { firstArrayString(body, "search_queries").orEmpty() }
            val sliced = if (q.length > 60) q.take(60) + "…" else q
            if (sliced.isNotEmpty()) trf("搜索了 {0}", sliced) else tr("搜索了网页")
        }

        "create_skill" -> {
            val sk = jsonString(body, "name").orEmpty()
            if (sk.isNotEmpty()) {
                trf("使用插件 Skill Creator：创建技能 {0}", sk)
            } else {
                tr("使用插件 Skill Creator")
            }
        }

        "delegate_subagents" -> {
            val n = countArrayItems(body, "tasks")
            if (n > 0) {
                trf("使用插件 Multi-Agent：并行委派 {0} 个子智能体", n)
            } else {
                tr("使用插件 Multi-Agent：并行委派 子智能体")
            }
        }

        "goal_verify" -> {
            // 目标模式的价值在于「判定是可见的」，只写「验证了目标」等于把证据藏起来
            val verdict = jsonString(body, "verdict").orEmpty().uppercase()
            val label = when (verdict) {
                "PASS" -> tr("目标已验证通过")
                "FAIL" -> tr("目标未达成")
                "BLOCKED" -> tr("无法观察，未判定")
                "SKIP" -> tr("无可观察面")
                else -> tr("验证了目标")
            }
            val round = jsonNumber(body, "round")
            val rd = if (round > 0) {
                val max = jsonNumber(body, "max_rounds")
                val maxText = if (max > 0) "$max" else "?"
                trf("（第 {0}/{1} 轮）", round, maxText)
            } else {
                ""
            }
            trf("使用插件 目标模式：{0}{1}", label, rd)
        }

        // 手机操控（phone.*）全部映射成中文动作描述，不暴露原始工具名
        "screen_observe" -> tr("观察手机当前屏幕控件")
        "screen_wait_change" -> {
            val expect = jsonString(body, "expect_text").orEmpty()
                .ifEmpty { jsonString(body, "expect_package").orEmpty() }
            if (expect.isNotEmpty()) trf("等待界面出现 {0}", expect.take(24)) else tr("等待屏幕变化")
        }
        "ui_click" -> {
            val act = when (jsonString(body, "action").orEmpty().lowercase()) {
                "double_click" -> tr("双击")
                "long_press" -> tr("长按")
                else -> tr("点击")
            }
            val target = jsonString(body, "text").orEmpty()
                .ifEmpty { jsonString(body, "content_desc").orEmpty() }
                .ifEmpty { jsonString(body, "ref").orEmpty() }
            if (target.isNotEmpty()) "$act「${target.take(24)}」" else trf("{0}屏幕位置", act)
        }
        "ui_gesture" -> {
            val rawAct = jsonString(body, "action").orEmpty().lowercase()
            when (rawAct) {
                "scroll_to" -> {
                    val needle = jsonString(body, "target_text").orEmpty()
                        .ifEmpty { jsonString(body, "content_desc").orEmpty() }
                    if (needle.isNotEmpty()) trf("滚动查找 {0}", needle.take(24)) else tr("滚动查找目标")
                }
                "pinch" -> tr("双指缩放")
                "seek" -> tr("拖动滑块")
                else -> {
                    val act = when (rawAct) {
                        "drag" -> tr("拖拽")
                        "scroll" -> tr("滚动")
                        else -> tr("滑动")
                    }
                    val dir = jsonString(body, "direction").orEmpty()
                    if (dir.isNotEmpty()) trf("向 {0} {1}", dir, act) else trf("{0}屏幕", act)
                }
            }
        }
        "ui_input" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "clear" -> tr("清空输入框")
            "select_all" -> tr("全选输入内容")
            "select_range" -> tr("选择部分文本")
            "copy" -> tr("复制文本")
            "paste" -> tr("粘贴文本")
            "submit" -> tr("提交输入")
            "append" -> tr("追加输入文本")
            else -> tr("输入文本")
        }
        "ui_batch" -> tr("连贯执行同页多步手机操作")
        "ui_global_action" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "back" -> tr("执行系统返回")
            "home" -> tr("回到手机桌面")
            "recents" -> tr("打开最近任务")
            "notifications" -> tr("展开通知栏")
            "quick_settings" -> tr("展开快捷设置")
            "power_dialog" -> tr("打开电源菜单")
            "lock_screen" -> tr("锁定屏幕")
            else -> tr("执行系统按键")
        }
        "app_manage" -> {
            val app = jsonString(body, "app_name").orEmpty()
                .ifEmpty { jsonString(body, "package_name").orEmpty() }
            when (jsonString(body, "action").orEmpty().lowercase()) {
                "list", "find" -> if (app.isNotEmpty()) trf("查找应用 {0}", app) else tr("读取已安装应用")
                "open_uri" -> tr("通过链接直达应用")
                "extract_apk" -> if (app.isNotEmpty()) trf("提取安装包 {0}", app) else tr("提取应用安装包")
                "close" -> if (app.isNotEmpty()) trf("关闭应用 {0}", app) else tr("关闭当前应用")
                "switch" -> if (app.isNotEmpty()) trf("切换到 {0}", app) else tr("切换应用")
                else -> if (app.isNotEmpty()) trf("打开应用 {0}", app) else tr("打开应用")
            }
        }
        "system_setting" -> {
            val item = when (jsonString(body, "setting").orEmpty().lowercase()) {
                "volume" -> tr("音量")
                "brightness" -> tr("屏幕亮度")
                "rotation" -> tr("自动旋转")
                "dnd" -> tr("勿扰模式")
                "screen_timeout" -> tr("休眠时长")
                "wifi", "wi-fi" -> "Wi-Fi"
                "bluetooth" -> tr("蓝牙")
                "hotspot" -> tr("个人热点")
                "location" -> tr("定位服务")
                "nfc" -> "NFC"
                "airplane" -> tr("飞行模式")
                "battery_saver" -> tr("省电模式")
                else -> tr("系统设置")
            }
            when (jsonString(body, "action").orEmpty().lowercase()) {
                "set" -> trf("调整{0}", item)
                "open_panel" -> trf("打开{0}设置面板", item)
                else -> trf("查询{0}", item)
            }
        }
        "screenshot" -> tr("截取手机屏幕")
        "screen_analyze" -> tr("识别屏幕画面")
        "screen_record" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "start" -> tr("开始手机录屏")
            "stop" -> tr("停止并保存录屏")
            else -> tr("查询录屏状态")
        }
        "audio_record" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "start" -> tr("开始麦克风录音")
            "pause" -> tr("暂停录音")
            "resume" -> tr("继续录音")
            "stop" -> tr("停止并保存录音")
            else -> tr("查询录音状态")
        }
        "notifications" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "expand_shade" -> tr("展开通知栏")
            "open" -> tr("打开通知")
            "clear" -> tr("清除通知")
            "click_action" -> tr("操作通知按钮")
            else -> tr("读取可见通知")
        }
        "file_media" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "save_to_downloads" -> tr("导出文件到手机下载目录")
            "import_to_workspace" -> tr("导入文件到工作区")
            "pick" -> tr("调用系统选择器选文件")
            "move" -> tr("移动文件")
            "rename" -> tr("重命名文件")
            "delete" -> tr("删除文件")
            "open" -> tr("打开手机文件")
            "share" -> tr("分享手机文件")
            else -> tr("查看手机文件")
        }
        "calendar_reminder" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "list_events" -> tr("查询日程安排")
            "create_event" -> tr("创建日历日程提醒")
            "set_alarm" -> tr("设置系统闹钟")
            "set_timer" -> tr("设置倒计时")
            else -> tr("查看系统闹钟")
        }
        "communication" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "find_contacts" -> tr("查找联系人")
            "open_dialer" -> tr("打开拨号界面")
            "draft_sms" -> tr("起草短信")
            "send_sms" -> tr("发送短信")
            "share_text" -> tr("分享文本内容")
            "share_file" -> tr("分享文件")
            else -> tr("执行通讯操作")
        }
        "device_status" -> tr("查询手机设备状态")
        "net_traffic_inspect" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "start_capture" -> {
                val target = jsonString(body, "app_name").orEmpty()
                    .ifEmpty { jsonString(body, "package_name").orEmpty() }
                if (target.isNotEmpty()) trf("启动流量捕获：{0}", target.take(24)) else tr("申请并启动流量捕获")
            }
            "stop_capture" -> tr("停止流量分析 VPN")
            "request_keepalive" -> tr("申请系统后台保活")
            "list_flows" -> tr("读取脱敏流量列表")
            "wait_flows" -> {
                val target = jsonString(body, "app_query").orEmpty()
                    .ifEmpty { jsonString(body, "app_name").orEmpty() }
                    .ifEmpty { jsonString(body, "host_query").orEmpty() }
                    .ifEmpty { jsonString(body, "path_query").orEmpty() }
                if (target.isNotEmpty()) trf("实时抓取 {0} 流量", target.take(24)) else tr("实时等待抓取流量")
            }
            "set_target_apps" -> {
                val target = jsonString(body, "app_name").orEmpty()
                    .ifEmpty { jsonString(body, "package_name").orEmpty() }
                if (target.isNotEmpty()) trf("切换监测目标：{0}", target.take(24)) else tr("切换流量监测目标应用")
            }
            "domain_stats" -> tr("汇总外联域名统计")
            "flow_detail" -> tr("查看单条流量详情")
            "export_report" -> tr("导出流量分析报告")
            else -> tr("检查只读流量分析状态")
        }
        "task_control" -> tr("更新手机操控任务状态")
        "app_skill" -> when (jsonString(body, "action").orEmpty().lowercase()) {
            "get" -> {
                val id = jsonString(body, "id").orEmpty()
                if (id.isNotEmpty()) trf("读取应用技能「{0}」", id.take(24)) else tr("读取应用操作技能")
            }
            "save" -> tr("沉淀新的应用操作技能")
            "match" -> tr("匹配当前应用操作技能")
            else -> tr("检索应用技能库")
        }

        // 兜底也不能吐工具 ID
        else -> tr("调用了外部能力")
    }
}

/** 取 `"key": "value"` 里的字符串值。 */
private fun jsonString(json: String, key: String): String? {
    val m = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(json) ?: return null
    return unescape(m.groupValues[1])
}

/**
 * JSON 字符串反转义：必须单遍扫描，不能链式 replace，避免 `"C:\\new"` 中的 `\\n` 被拆成反斜杠加换行。
 */
private fun unescape(s: String): String {
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c != '\\' || i + 1 >= s.length) {
            sb.append(c); i++; continue
        }
        when (val n = s[i + 1]) {
            'n' -> { sb.append('\n'); i += 2 }
            't' -> { sb.append('\t'); i += 2 }
            'r' -> { sb.append('\r'); i += 2 }
            '"' -> { sb.append('"'); i += 2 }
            '\\' -> { sb.append('\\'); i += 2 }
            '/' -> { sb.append('/'); i += 2 }
            'u' -> {
                if (i + 5 < s.length) {
                    s.substring(i + 2, i + 6).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                    i += 6
                } else {
                    sb.append(n); i += 2
                }
            }

            else -> { sb.append(n); i += 2 }
        }
    }
    return sb.toString()
}

/** 取 `"key": [ "a", "b" ]` 的第一个字符串元素。 */
private fun firstArrayString(json: String, key: String): String? {
    val m = Regex(""""$key"\s*:\s*\[\s*"((?:[^"\\]|\\.)*)"""").find(json) ?: return null
    return m.groupValues[1]
}

/**
 * 数 `"key": [ … ]` 的元素个数（只用于「委派了 N 个子智能体」）。
 *
 * 与网页端同一口径：数组里是对象、字符串还是数字都各算一项 ——
 * 此前这里只认对象与字符串，`tasks: [1,2,3]` 会被数成 0。
 */
private fun countArrayItems(json: String, key: String): Int {
    val start = Regex("""\"$key\"\s*:\s*\[""").find(json) ?: return 0
    var depth = 0
    var count = 0
    var i = start.range.last
    while (i < json.length) {
        val c = json[i]
        when {
            // 字符串字面量：内部可能有 [ { , ，必须整段跳过
            c == '"' -> {
                if (depth == 1) count++
                var j = i + 1
                while (j < json.length) {
                    if (json[j] == '\\') { j += 2; continue }
                    if (json[j] == '"') break
                    j++
                }
                i = j + 1
                continue
            }

            // 对象 / 数组：进入嵌套结构时它本身就是一个元素
            c == '{' || c == '[' -> {
                if (depth == 1) count++
                depth++
                i++
                continue
            }

            c == '}' || c == ']' -> {
                depth--
                if (depth == 0) return count
                i++
                continue
            }

            c == ',' || c.isWhitespace() -> { i++; continue }

            // 数字 / true / false / null
            else -> {
                if (depth == 1) count++
                var j = i
                while (j < json.length && !json[j].isWhitespace() &&
                    json[j] != ',' && json[j] != ']' && json[j] != '}'
                ) j++
                i = j
                continue
            }
        }
    }
    return count
}


/** 取 `"key": 12` 里的数字。 */
private fun jsonNumber(json: String, key: String): Int {
    val m = Regex(""""$key"\s*:\s*(\d+)""").find(json) ?: return 0
    return m.groupValues[1].toIntOrNull() ?: 0
}
