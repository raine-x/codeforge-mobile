# AGENTS.md — AI 工作准则

> 开工前读第 2、3 节；收尾对照第 8 节。违反第 4 节（三份记录）的产出视为**未完成**。

---

## 1. 项目边界

CodeForge-Go 的 Android 宿主壳。Go 内核是 AI 编码 agent（原本配网页界面），本项目把它做成原生 App：
Kotlin + Compose（无 XML 布局），内核以预编译 `libcodeforge.so` 独立进程运行，REST + WS 通信。

```
CodeForgeAPP/
├── README.md                                 主门面文档（仅主 README 留在根目录）
├── docs/                                     对外文档（README_ZH.md / README_EN.md / 方案文档）与统一媒体目录（docs/media/）
├── person/                                   个人文档与草稿（已加入 .gitignore，不进版本库）
├── LICENSE / COPYING                         GNU GPL v3.0 + 商业授权双许可 + 第三方组件清单（2653603072@qq.com）
├── AGENTS.md · 工作进程.md · 改动历史.md       三份记录（见第 4 节）
├── docs/android-native-plan.md               方案与架构（不属于三份记录）
├── app/src/main/java/com/hxy/codeforge/      Kotlin + Compose
└── app/src/main/jniLibs/arm64-v8a/           libcodeforge.so + libopenrender.so（预编译产物）
```

**硬边界**
- **`.so` 源码不在本仓库**：内核与 OpenRender（含 JNI 桥补丁、构建脚本、字体子集）只以预编译产物入库。
  材料在仓库外 `D:\code\CodeForgeAPP-private\`；内核原仓库在 `C:\Users\26536\Desktop\Code\CodeForge-GO`。
  **未经确认不得把源码/构建材料重新引入本仓库**，也不得改上面两个外部源码仓库。
- **包名 `com.hxy.codeforge`**：Kotlin 包、namespace、applicationId、JNI 符号、proguard keep 五处同步（P-047）。
- **禁止引入密钥、依赖源与个人配置**：严禁将任何密钥、外部依赖源（如 `source/`、`OpenRender/` 或第三方源码克隆）以及个人本地配置（如 `local.properties`、私有签名文件、明文密钥配置）引入本仓库。
- **文档与媒体目录规范**：仅主 `README.md` 留在仓库根目录，其余对外文档放 `docs/`，所有被引用的 GIF / PNG 等媒体资源统一放 `docs/media/`；个人文档与本地草稿统一放 `person/` 并加入 `.gitignore`。
- **清理旧版本产物与构建垃圾**：编译新版本后，必须立即删除旧版本的安装包（如旧版 `.apk`/`.aab`）、旧版 `jniLibs` 备份与构建垃圾。
- **每次打包自增 0.01 版本号**：每次打包（release 构建）前，必须在 `app/build.gradle.kts` 中将 `versionName` 自增 `0.01`（例如 `2.0.5` → `2.0.6`），并同步将 `versionCode` 自增 `1`，确保应用内更新能够识别并触发升级。
- **每次发布新版本时，必须同步更新 Gitee 更新仓库**（`https://gitee.com/cola_estarhy/update.git` 的 `codeforge-app/` 目录）：在临时克隆中保留其余项目目录，写入新版 release APK 与 `latest.json`（含 `appId`、`appName`、`platform`、`versionCode`、`versionName`、`sizeBytes`、`sha256`、`downloadUrl`、`changelog`、`updatedAt`），采用单 commit `--orphan` 强推防膨胀；严禁将 `update.git` 添加为本仓库的 remote。
- **未经确认不删除文件/目录**（尤其仓库外的用户数据）；不执行与任务无关的破坏性操作。

---

## 2. 架构分层

### 2.1 分层与数据流

```
入口层  MainActivity / CodeForgeApp        建窗口、主题、通知、拉起 CoreService、启动流水线
状态层  ui/ChatViewModel                   唯一状态源 ChatUiState（把事件折叠成界面状态）
界面层  ui/**（AppRoot · chat · sessions · settings · browser · common · theme）  纯 Compose
协议层  core/CoreTransport + HttpCoreTransport   JSON 帧 ⇄ CoreEvent（HTTP + WS）
内核层  libcodeforge.so                    独立进程，127.0.0.1:<随机端口>，Cookie 鉴权
```

**单向数据流**：用户操作 → ViewModel → transport → 内核 → WS 推帧 → 解析成 `CoreEvent` →
折进 `ChatUiState` → Compose 重组。跨层共用只有 `model/CoreModels.kt`（纯数据类）。

### 2.2 各层职责

| 层 | 文件 | 职责 |
|---|---|---|
| 入口 | `MainActivity.kt`、`CodeForgeApp.kt` | 建窗口、edge-to-edge、状态栏显隐、通知权限、拉起 CoreService、首启流水线（§2.5） |
| 状态 | `ui/ChatViewModel.kt` + `ChatViewModel{Sessions,Models,Plugins,Workspace}.kt` + `ChatStateFold.kt`（`onEvent` 的纯折叠函数，可纯 JVM 单测） | 唯一状态源、事件折叠、发送串行队列、项目/工作区、模型/插件配置、后台任务、页面元素登记 |
| 界面·骨架 | `ui/AppRoot.kt` | 竖屏单栏抽屉 / 横屏双栏（侧栏+聊天）、“环境准备中”遮罩、顶栏/横幅/问候页、弹层挂载、内置浏览器浮层 |
| 界面·聊天 | `ui/chat/` | `MessageList`（贴底跟随、回到最新、探索分组）· `MessageBubble`（气泡/思考/操作行）· `OpenRenderMessage`（IR→Compose 排版、媒体围栏路由、HTML 块）· `MessageBlocks`（媒体与附件渲染、`LocalAttachmentRoot`）· `Composer` + `ComposerPanels`（悬浮输入卡、附件/技能弹层、四态主按钮、双引擎语音、模型弹层、@ 补全）· `ToolCard` / `ToolLabels` / `ApprovalCardView` / `ActionPanel` / `BackgroundTasksSheet` / `ModelPickerSheet` / `StatusStrips` |
| 界面·浏览器 | `ui/browser/` | `BrowserOverlay`（全屏页）· `PageBridge`（JS 桥 `window.__cf`）· `BrowserWebView` · `HtmlBlockView`（流内 HTML 块）· `HtmlDetection`（裸 HTML 判定/合并）· `BrowserModels` / `BrowserController` |
| 界面·文件 | `ui/files/` | `FileManagerSheet`（当前工作区/默认空间/全部工作区/手机存储/暂存缓存统一文件浏览、目录选择器模式、一键设为侧栏项目、搜索排序、预览/播放、导入导出、重命名与安全删除、引用与装入附件） |
| 界面·精修 | `ui/imageeditor/` | `ImageGradeEngine`（零依赖纯 Kotlin Snapseed 级非破坏性调色内核：OKLab 控制点、划区蒙版、8 色 HSL、单调三次样条曲线、细节/暗角/滤镜/几何变换，纯 JVM 可单测）· `ImageEditorSheet`（全屏暗房交互编辑器，接入聊天全屏查看、文件管理与输入卡附件面板） |
| 界面·会话 | `ui/sessions/` | `SessionPane`（项目分组/侧栏）· `ProjectPanel` · `McpSidebarPanel`（已安装/插件商店双 Tab 面板）· `PluginDetailSheet` · `SessionActionsSheet` |
| 界面·设置 | `ui/settings/` | `AppSettings`（Compose 状态 + 加密 SharedPreferences）· `SettingsSheet`（6 大分类二级页：模型服务/通用与外观/能力与扩展/运行与内核/数据与文件/关于与更新）+ `SettingsModelSection` · `AboutUpdateSection`（Gitee 更新检查与诊断入口）· `PhoneControlSettings` + `PhoneControlDialogs` · `FileTransferSection` · `StorageSection` · `ModelEditorSection` · `KernelSettingsSection` · `EnvPackagesSection` |
| 界面·通用 | `ui/common/` `ui/theme/` | `AppStrings` + `AppTranslations{Core,Chat,Settings,PhoneFiles}`（纯 Kotlin 四语词典与系统语言映射，`tr`/`trf`）· `Responsive`（三档判定）· `Glyphs`（图标库）· `NoRipple` · `DeviceRotation`（已停用的旧内容旋转遗留实现）· `StatusBarVisibility`（主窗+弹层状态栏显隐同步）· `Theme.kt`（暖色配色/字体/`AppBackground`） |
| 界面·提示词 | `ui/CapabilityPrompt.kt` | 注入给模型的「客户端渲染能力」说明与注入标记（P-042 / P-054） |
| 协议 | `core/` | `CoreTransport`（`CoreEvent` + 接口）· `HttpCoreTransport`（HTTP+WS 自愈重连，帧交给 `CoreFrames`）· `CoreFrames`（一种帧一个解析器的注册表，纯 org.json，可纯 JVM 单测）· `AttachmentParsers` · `EnvProbe` |
| 服务 | `core/` | `CoreService`（specialUse 前台服务：拉起 `.so`、PORT 握手、退避重启）· `AppUpdater`（Gitee Update Hub 清单探测、APK 下载校验与 `FileProvider` 安装）· `KernelApi`（REST 客户端，Cookie 同 WS）· `KernelConfig`（设置 ↔ local.yaml）· `ModelPresets`（国内外常见模型上下文规格预设与 ≥128K 默认兜底）· `EnvKit`（proot+Alpine、`$CELL` 单根、cfrun、软件包）· `StorageManager`（3 级分层目录审计、配额/过期自动清理、孤立工作区识别与安全删除）· `BuiltinSkills` · `PluginInstaller`（`.cfplugin` 校验与原子安装）· `PluginStoreClient`（远端插件商店索引拉取、SHA-256 下载校验与自定义源）· `PluginSkills`（多工作区技能同步）· `LiveTransport`（进程级 WS holder）· `ApprovalReceiver`（通知 action） |
| 语音 | `voice/CloudVoice.kt` | 云端识别（OpenAI 兼容 `/audio/transcriptions`）：16k PCM → WAV → multipart |
| 模型 | `model/CoreModels.kt`、`model/PluginModels.kt` | 纯 data class / enum，无逻辑无 Android 依赖 |
| 渲染 | `render/` | `OpenRenderNative`（JNI 封装，加载失败进程级判死退纯文本）· `RenderIr`（IR 解析、delta 应用、公式定界符归一） |
| 手机操控 | `phone/` | `PhoneModels` · `PhoneControlPrefs` · `PhoneScope` · `PhoneRuntime` · `PhoneArtifactStore` · `PhoneAppSkillStore` · `PhoneMacroRecorder` · `PhoneTaskController` · `PhoneConfirmationGate` · `PhoneSkillDeployer` · `PhoneToolRegistry` · `PhoneMcpServer` · `PhoneToolDispatcher` · `PhoneObservationService` · `PhoneActionOverlay` · `PhoneVisionAnalyzer` · `PhonePermissionActivity` · `PhoneMediaService` · `PhoneNotificationService` · `PhoneActionReceiver` · `PhoneSystemCapabilities` · `PhoneCommands` |
| 流量分析 | `netinspect/` | `NetInspectModels` · `NetPacketParser`（IPv4/TCP/UDP/ICMP/DNS A记录/TLS SNI/明文 HTTP 解析与敏感头强制脱敏）· `NetTrafficStore`（环形缓存/实时流事件/按应用域名路径筛选/工作区导出）· `NetCaptureService`（内置只读 `VpnService`，强制排除本软件与黑名单，流控 TCP + 持久 NAT UDP + QUIC 降级 + 按 UID 归属应用）· `TrafficSkillDeployer`（`@traffic`/`@流量分析` 引导技能） |

`voice/` 不碰内核帧，是跨界面能力（Composer 输入 + 设置页状态），不引 Compose 之外的 Android UI。
`render/` 只服务界面：只做 Markdown → IR，不画像素；`core/`、`ChatViewModel` 不许依赖它。
`phone/` 承载自主手机操控环回 MCP 服务与系统能力封装，不许引入 Compose UI 依赖；界面层通过 `PhoneControlPrefs` / `PhoneTaskController` / `PhoneArtifactStore` / `PhoneConfirmationGate` 的只读 StateFlow 与控制方法交互。

### 2.3 层间规则（硬性）

1. **界面层不许碰协议层**：`ui/` 不许 `import ...core.HttpCoreTransport`。要新数据就加 `ChatUiState` 字段。
2. **界面层不许有自己的业务状态**：展开/折叠可用 `rememberSaveable`；会话/消息/运行态一律来自 `ChatUiState`。
3. **状态层不许碰 Android UI**：`ChatViewModel` 只依赖 `CoreTransport` 与 `model`，不引 Compose。
4. **协议层不依赖界面**：`core/` 不许 import `ui/`；事件用 `CoreEvent`，不把原始 JSON 透传给上层。
5. **模型层保持纯粹**：`CoreModels.kt` 只有 data class / enum。
6. **服务层不参与业务**：`CoreService` 只管进程拉起、存活、重启。
7. **渲染引擎层只服务界面**：`render/` 不依赖 `ui/`、`core/`、`ChatViewModel`。

### 2.4 改功能该动哪层

| 想做什么 | 改哪里 |
|---|---|
| 气泡样式/间距/圆角 | `ui/chat/MessageBubble.kt` |
| 横竖屏断点或分栏宽度 | `ui/common/Responsive.kt`、`ui/AppRoot.kt` |
| 横竖屏旋转策略 | `AndroidManifest.xml`（不锁方向）+ `MainActivity.resolveRequestedOrientation`（跟随系统原生旋转 / 锁定竖屏） |
| 语音输入（语言/交互/降级） | `ui/common/VoiceInput.kt` → `ui/chat/Composer.kt`（云端 → 系统 `SpeechRecognizer`） |
| 云端语音配置 | `AppSettings.sttCloud*` + `SettingsSheet` 的 Voice 段 + `voice/CloudVoice.kt` |
| 输入框行为（多行、发送键） | `ui/chat/Composer.kt` |
| 贴底跟随 / 回到最新 | `ui/chat/MessageList.kt`（P-001 / P-002） |
| 流式吐字掉帧（增量合帧、思考分块排版、贴底方式） | `ChatViewModel.onEvent` 的合帧窗口（`STREAM_BATCH_WINDOW_MS` / `mergeStreamBatch`）+ `ui/chat/MessageBubble.kt` 的 `LiveThinkingText`（P-071） |
| 配色 / 字体 / 深色 / 背景图 | `ui/theme/Theme.kt` |
| Markdown 解析范围 | 引擎源码不在仓库（重编 `.so` 走 LICENSE 邮箱）；壳侧解析在 `render/RenderIr.kt` |
| 正文排版（标题/列表/表格/代码块/公式外观） | `ui/chat/OpenRenderMessage.kt` |
| 公式定界符兼容 | `render/RenderIr.kt` 的 `normalizeMathDelimiters`（P-028） |
| 公式中文渲染 | 引擎侧 `install_unicode_font` 随源码移出仓库（P-039） |
| 表格列宽 | `OpenRenderMessage.kt` 的 `columnWidths`（按实际宽度分配，别退回字符数加权） |
| 可交互网页 / 元素挑选 | `ui/browser/` + `OpenRenderMessage.kt` 的 `mergeHtmlBlocks`；引擎没有 Html 块（P-041 / P-049 / P-050） |
| 注入给模型的能力说明 | `ui/CapabilityPrompt.kt` 的 `CLIENT_CAPABILITY_PROMPT`（P-042；改通道清单必须跑 `CapabilityPromptTest`，P-054） |
| 横屏侧栏折叠 | `AppRoot` 的双栏布局（`sidebarCollapsed` + 宽度过渡）+ `TopBar.onToggleSidebar` |
| 模型库 / 探测 / 测试连接 | `KernelApi.discoverModels` / `testModel`（字段名必须与内核 `modelTestReq` 一致，P-043） |
| 供应商显示 | `ModelPickerSheet.buildProviderEntries` + `Composer` 的 provider 派生（身份用 id，P-044 / P-045） |
| 消息块渲染（SVG/图片/视频/音频/原样） | `ui/chat/MessageBlocks.kt` + `CoreModels` 的 verbatim 字段（视频见 P-055） |
| 工具卡片 / diff 着色 | `ui/chat/ToolCard.kt`、`ToolLabels.kt` |
| 上下文表 / 任务清单 / 子智能体卡 | `ui/chat/StatusStrips.kt` |
| 选择模型弹层 | `ui/chat/ModelPickerSheet.kt` |
| 设置项（语言/旋转/语音/外观/内核） | `AppSettings`（存储+系统语言初始化）+ `SettingsSheet`（弹层）+ `ui/common/AppStrings.kt` & `AppTranslations*.kt` |
| 状态栏显隐（默认隐藏） | `AppSettings.showStatusBar` + `MainActivity` + `ui/common/StatusBarVisibility.kt`（同步主窗与所有 `ModalBottomSheet` Dialog 窗） |
| 附件选择/上传/预览 | `Composer`（stage → outbox）+ `ChatViewModel.uploadAttachments`（<20MiB 走 `/api/upload_file`，≥20MiB 或服务端拒收自动直写 `<workspace>/imports/` 并剥离 WS `attachments[]`）+ `MessageBlocks` 的 `LocalAttachmentRoot`（P-034） |
| 手机文件导入/导出与统一管理 | `EnvKit` 文件传输/文件管理原语 + `ui/files/FileManagerSheet.kt` + `ui/settings/FileTransferSection.kt` |
| 图片精修与划区调色（原生 + 内核） | App 侧：`ui/imageeditor/`（`ImageGradeEngine.kt` + `ImageEditorSheet.kt`）+ 入口（`MessageBlocks.kt` / `FileManagerSheet.kt` / `Composer{,Panels}.kt` / `ToolLabels.kt`）；Go 内核侧：`pkg/tools/builtin/image_{edit,grade}.go`（`edit_image` 工具，纯 Go 零第三方依赖） |
| 存储空间审计、自动配额与清理 | `core/StorageManager.kt` + `EnvKit.cleanupOrphanDirs` + `phone/PhoneArtifactStore.pruneMissing` + `ui/settings/StorageSection.kt` |
| 内置技能 | `assets/builtin-skills.zip` + `core/BuiltinSkills.kt`；frontmatter 必须扁平单行（P-052） |
| 动态插件包（`.cfplugin` 导入/启停/密钥/多工作区技能同步） | `model/PluginModels.kt` + `core/PluginInstaller.kt` + `core/PluginSkills.kt` + `ui/sessions/McpSidebarPanel.kt` / `PluginDetailSheet.kt` |
| 手机操控插件（`@phone` / 内嵌 MCP / 应用技能库 / 权限 / 黑名单 / 确认 / 操作动画 / 录屏录音 / 产物） | `phone/`（`PhoneMcpServer` · `PhoneToolRegistry` · `PhoneToolDispatcher` · `PhoneAppSkillStore` · `PhoneObservationService` · `PhoneActionOverlay` · `PhoneMediaService` · `PhoneNotificationService` · `PhoneSystemCapabilities`）+ `assets/phone-app-skills.zip` + `ChatViewModel{,Models,Plugins}.kt` + `ui/settings/PhoneControl{Settings,Dialogs}.kt` + `ui/AppRoot.kt` |
| 环境软件包（增删包/探测命令） | `EnvKit` 的 `packages`；probe 不许带管道（P-051） |
| @ 补全候选 | `Composer` 的 `mentionCandidates` / `mentionMatches`；LazyColumn + heightIn，不许 `take(n)` 截断（P-053） |
| 后台脚本任务 | 内核 `pkg/tasks` + `/api/tasks` + `BackgroundTasksSheet` + `ChatViewModel.refreshTasks/startTask/killTask` |
| 内核运行设置（生成/重试/压缩/子智能体/通知） | `KernelSettingsSection` → `ChatViewModel` → `KernelApi` |
| 首启「环境准备」流程 | `EnvKit` + `CodeForgeApp.kt`，并同步 §2.6 |
| 审批卡片字段/按钮 | `CoreModels` → `ApprovalCardView` → `HttpCoreTransport` 的 `hitl_request` 分支 |
| **新增内核事件** | ① `CoreTransport` 加 `CoreEvent` 子类 ② `ChatViewModel.onEvent` 加分支 ③ `CoreFrames` 登记该帧的解析器（帧名/键名以 `pkg/agent/agent.go` 与 `pkg/server/ws_handler.go` 为准，注意 P-008） |
| 协议字段名 / 新增字段 | `CoreFrames` 对应解析器与 `parseSessions`/`parseHistory` |
| 加新页面 | `ui/` 下新建包，在 `AppRoot` 挂入口 |
| 加新状态字段 | `ChatUiState` + `onEvent` 对应分支 |

### 2.6 首启流水线

步骤全部注册在 `CodeForgeApp.onCreate`，顺序固定，新增必须同步本节：

1. 崩溃落盘（`filesDir/logs/crash-*.txt`，留 5 份）+ `ProcessLifecycleOwner` 维护前后台可见性；
2. `AppSettings.init`（首帧前必须完成）；
3. `PhoneRuntime.init`（初始化手机操控偏好、产物元数据与执行历史并确定默认工作区）与 `NetTrafficStore.init`（恢复持久化的流量捕获范围、持续监测配置与保活复活标记）；
4. 附件孤儿清理（`attachments/` 下超 7 天）；
5. `EnvKit.ensureReady`：解压 `env-kit.tgz`（proot）与 `rootfs-alpine.tgz` 到 `filesDir`，生成 `usr/bin/cfrun`；期间盖「环境准备中」遮罩，成功写 `.ready`，失败不挡屏可重试。**一切锚定 `filesDir` 单根**，内核经 `CF_EXEC_WRAPPER` 走 cfrun；
6. 通知渠道与内核进程：`CoreService.ensureChannel()`；`MainActivity.onStart` 每次 `startForegroundService`（幂等），PORT 握手与退避重启都在 CoreService。

规则：任何「首启要做、之后跳过」的步骤一律走这条流水线，状态用 `EnvKit` 的 Status 模式（Idle/Preparing/Ready/Failed），**不要各自发明**。

---

## 3. 开工前必读

1. `README.md`（门面）、`README_ZH.md`（详版）
2. `工作进程.md`（做到哪、下一步）
3. 本文件第 2 节（分层）与第 9 节（坑）
4. `docs/android-native-plan.md`（为什么这么设计、已知风险）
5. 要改的文件本身

**不许**只看待办清单就动手 —— 约束往往在分层规则与坑列表里。

---

## 4. 三份记录（强制）

| 文件 | 只管 | 不管 |
|---|---|---|
| `AGENTS.md` | 分层、编辑准则、验证标准、提交规范、坑、边界 | 进度、逐次改动 |
| `工作进程.md` | 待办（`- [ ]`/`- [x]`，分组 A/B/C）、已办摘要、待决策、已知问题 | 改了哪个文件、为什么这么设计 |
| `改动历史.md` | 每次改动的时间/文件/类型/改了什么/为什么 | 还没做的事 |

**必须写的时机**
- 踩坑并修掉 → 第 9 节新增 `P-0XX`（写可执行规则，不写故事）
- 新增/调整架构层、约束变化（版本锁定/ABI/targetSdk）→ 第 2 节与第 9 节约束表
- 完成待办 → 勾选；发现新待办 → 加进分组；状态实质变化 → 更新「一句话现状」
- **任何**文件被创建/修改/删除/重命名之后 → 追加 `改动历史.md`（含文档本身）

`改动历史.md` 格式（按时间**正序**追加，不覆盖）：

```markdown
## YYYY-MM-DD HH:MM · 标题
### 描述      为什么做，解决什么问题
### 涉及文件   | 时间 | 文件 | 类型 | 改动内容 |（具体到哪一行/哪个函数）
### 验证      只写已实际执行的构建、单测、lint 与产物结果（不写「运行时未验证/待真机确认」等未验证说明，真机测试由用户手动完成）
```

---

## 5. 编辑准则

**改之前**：先读再改（要改的文件完整读一遍）；先查再问；涉及运行中程序先确认状态；按 §2.4 定位层级，不跨层改。

**改的时候**：最小改动（不顺手重构、不顺手改格式）；保持既有风格（中文注释、讲「为什么」、不用 emoji）；新增依赖要在 `改动历史.md` 说明理由/版本/体积。

**注释**：解释「为什么这样」与「不这样会怎样」，不复述代码。

```kotlin
// 好：只用「手指在拖」判定，不能用 isScrollInProgress ——
// 后者把程序化滚动也算进去，流式跟随里我们自己调的 scrollToItem 会让它短暂为 true。
// 差：判断是否被拖动
```

---

## 6. 验证准则

**「构建成功」不是结论。** 回复里必须给出**产物路径、文件名、大小**，并注明验证到第几级。
可靠性从高到低：

1. **跑起来断言**（装上设备实际操作）
2. **读产物内部结构**（解包 / `aapt2 dump` / 看 dex）
3. **A/B 对照**（改前改后各跑一次）
4. **静态检查**（读代码、查 API 签名）

拿不准就说拿不准，不要用「应该」「理论上」包装。`改动历史.md` 的「验证」栏只写实际跑过的检查与产物信息，不写「运行时未验证」「第 1 级未验证」「未装机」等声明（设备端由用户手动测试）。
注意：增量构建可能报 `UP-TO-DATE` 骗人（新增文件未编译），必要时 `--rerun-tasks`。
需要模拟器测试时提醒用户。

---

## 7. 提交

**禁止主动提交和推送** —— 只在用户明确要求时执行，且只推本仓库 `origin`。
不要 `git add -A`（用户常同时持有未提交改动）；不要 `--no-verify`。

---

## 8. 任务结束前自检

- [ ] `工作进程.md` 已勾选/新增
- [ ] `改动历史.md` 已追加本次全部改动（含文档本身）
- [ ] 改了分层或踩到新坑 → `AGENTS.md` 第 2 / 第 9 节已同步
- [ ] 「验证」栏只写已执行的检查与产物结果（不写未验证声明）
- [ ] 没有跨层改
- [ ] 没有主动 commit / push，没有 `git add -A`
- [ ] 没有把 `.so` 源码或构建材料重新引入仓库
- [ ] 涉及打包 → `app/build.gradle.kts` 的 `versionName` 已自增 `0.01` 且 `versionCode` 已 `+1`
- [ ] 回复里说清了：改了什么、已跑通的构建/单测/产物情况

---

## 9. 已经踩过的坑

> 仅在遇到相关问题时查。编号被代码注释大量引用（`见 P-0XX`），**只压缩文字，不许改号**。

### P-001 · 贴底跟随不能用 `isScrollInProgress`
`MessageList.kt`。它把程序化滚动也算成拖动 → 流式输出时自动跟随会断。改用 `interactionSource.collectIsDraggedAsState()`。

### P-002 · `scrollToItem(lastIndex)` 不等于滚到底
它把第 index 项**顶部**对齐视口顶部。末尾垫 1dp 哨兵 item 再滚到它。

### P-003 · 内核鉴权是 Cookie，不是 `?token=`
`server.go` 的 `validToken()` 只读 `codeforge_token` Cookie。连接顺序必须是「先 GET `/` 收 Cookie，再连 `/ws`」。

### P-004 · `Row` 里的长文本要 `weight(1f)`
不加就超出即裁，中文长句最明显。

### P-005 · `dataSync` 前台服务在 Android 15+ 有 6 小时/天上限
已改 `specialUse` + `FOREGROUND_SERVICE_SPECIAL_USE` + `<property>`。常驻服务先查配额。

### P-006 · git 命令的作用域永远是「当前目录」
本仓库 `origin` 是 `code-forge-m`；`source/` 等 vendored 目录里是**另一个仓库**（P-048）。写操作前先 `git remote -v`。

### P-007 · KDoc 里出现 `*/` 会提前终止块注释
写「通配路径」（`tool_*/`、`a/**/b`）要展开或改成「…… 等」。编译报「注释行语法错」先查这个。

### P-008 · 内核同名帧的载荷键不统一
`sessions` 帧的数组叫 `items`（`ready` 帧叫 `sessions`）；`warn` 的错误键是 `error`。**逐帧核对构造点的 map 字面量**，不能从相似帧类推（REST 同理：`/api/models/list` 是 `{models, providers, active}`）。

### P-009 · 锁竖屏 + 内容自旋转的两个边界
① 对调宽高后必须 `align(Center)`，否则内容偏出；② IME 与 M3 弹层是**独立窗口**，不随内容旋转 —— 这是该路线的固有边界，不是 bug。

### P-010 · 「物理量 → 屏幕变换」必须真机校准
传感器方位角与屏幕坐标系手性不同，纸面推导会差一个符号（实测反了 180°）。旋转、缩放、迟滞阈值同理。

### P-011 · assets 压缩包要 `openFd` 精确长度必须 `noCompress`
否则只能流式读、拿不到总长。反过来：只流式读的包**不要**进白名单（压缩更省体积）。

### P-012 · AAPT2 会自动解压 `.gz` 资产并去后缀
`x.tar.gz` 在包里变成 `x.tar`。用 `.tgz` / `.zip` / `.tar`；`noCompress` 拦不住。

### P-013 · `WindowInsets.get*()` 返回像素
直接 `.dp` 当 dp 用会按密度放大 N 倍。必须过 `with(density) { px.toDp() }`。

### P-014 · proot 移出 Termux 目录必须显式给两个环境变量
`PROOT_TMP_DIR`（默认 `/tmp`，Android 不可写）与 `PROOT_LOADER`（默认指向 Termux 路径）；绑定前先 `[ -e ]` 探测宿主路径存在。**落盘脚本不会随 APK 自动更新** —— 升级逻辑要配「已就绪也重写」的下发层。

### P-015 · 并行会话同仓开发：补齐前先全仓查重
「缺什么补什么」前先 `grep -rn 符号名`；优先改既有文件，别新建可能撞名的组件。

### P-016 · 原生库二次异常是 `NoClassDefFoundError`
`System.loadLibrary` 失败一次后该类被标记初始化失败，后续抛 `LinkageError` 家族（不是 `Exception`）。catch 要盖 `LinkageError` + 进程级 `nativeDead` 标记，不重试。

### P-017 · 含反斜杠的补丁必须直写文件
shell heredoc / python 字面量 / 工具参数各吃一层转义。用 Edit/Write 直写；编译器报 `Unsupported escape sequence` 先怀疑这个。

### P-018 · release 包资源被 R8 改名
`isShrinkResources` 时 `res/` 下搜不到原名。验证资源必须走 `aapt2 dump badging / xmltree / resources`，不能用 `unzip -l | grep` 下结论。

### P-019 · 连本地服务不能押注一次连接
内核刚 bind、accept 未就绪的毫秒窗口足以打死一次连接。做法：打业务端点 `/api/health` 探活 → GET `/` 取 Cookie → 连 WS → 退避 1/2/4/8s 重连；`Link(connected)` 与 `Ready` 分离；`disconnect()` 不 `shutdown` client。

### P-020 · Alpine 仓库源三个坑
① `repositories` 是**空文件**不是不存在（用 `ifBlank`）；② 版本目录必须带 `v`（`v3.24`）；③ 单镜像在移动网络会 404，默认写多家并列。

### P-021 · 外部包管理器的退出码 ≠ 功能可用
proot 下 `apk add` 报「failed to write database」，但包实际可用。判定改为「退出码 0 **或** probe 成功」。

### P-022 · 本地改完不能指望内核推帧刷新
删除/归档/重命名后内核**不推** `sessions`。先本地更新，再 `listSessions()` 拉一次真值对齐。

### P-023 · `AnimatedContent` 别塞进 `verticalScroll`
纵向约束无限 → 高度测量塌陷，新旧页永久叠在一起。要么把滚动下沉到子页，要么只用 `animateContentSize`。

### P-024 · 系统 Toast 位置在 Android 16 不可控
`setGravity` 被忽略、被手势条切。曾改为自绘浮层（`ToastHost`）；后按用户要求**改回系统 Toast 并删除自绘组件**：
`ChatViewModel` init 收集 `state.banner`，非 `retryable` / `openFileTransfer` 的提示直接 `Toast.makeText(...).show()` 后 `dismissBanner()`；
`retryable` / `openFileTransfer` 的带按钮横幅仍由 `BannerBar` 常驻展示。新增应用内一次性提示继续走 `toast(...)` 或写 `state.banner` 即可，不要再自绘 toast。

### P-025 · 同一路径不同 method 语义完全不同
`/api/plugins` 的 POST 是「添加」，启停走 **PATCH** 且字段是 `name` 不是 `id`。接端点前逐字核对 method + 字段名。

### P-026 · JNI 符号 = 包名 + 类名 + 方法名
改名即 `UnsatisfiedLinkError`（只在真机炸）。要同时满足：符号名对齐、R8 `-keep`、ELF `PT_LOAD` 对齐 ≥ 0x4000。

### P-027 · OpenRender IR 键名按类型分叉
`text/code` 用 `text`、`latex_inline` 用 `tex`、`image/audio` 用 `src` + `alt`。新块型一律对照 `json.rs` 的构造点，不要从相似 span 类推。

### P-028 · 公式定界符归一必须跳过代码围栏与 `$$` 内
否则代码里的 LaTeX 示例被改写、`\\[2pt]` 变成 `$$2pt]`。逐行状态机维护两个开关。

### P-029 · `sessions` 帧不带运行态
载荷里没有 busy，整体覆盖会把本地 `busy` 冲掉。列表帧到达时 `mergeBusy(incoming, previous)`。

### P-030 · `POST /api/workspace` 不防「有会话在跑」
跨项目切换必须壳侧先查 `sessions.any { it.busy }`，否则上一轮工具调用会落进新项目目录。

### P-031 · 三态 JSON 字段不能用 `optBoolean(key, false)`
`vision`/`video` 是 `Boolean?`：缺失/null/true/false 四态，「未声明 ≠ 否定」。先 `has() && !isNull()` 再取值。

### P-032 · `session` 帧不是 `history`
每条能确立会话 id 的事件（`session` / `history` / 换绑）都要同步 `currentSession`；id 变了就清空全部会话级派生状态。

### P-033 · 会话的工作区在创建那一刻写死
不能事后按会话 id 猜目录。未绑定工作区的会话统一用 `spaces/inbox`；新建会话前若根为空先 POST inbox。

### P-034 · 附件落点不能由壳侧猜
统一走 `POST /api/upload_file`（写进内核当前工作区 `attachments/`），气泡存**服务端返回的相对路径**，预览用 `LocalAttachmentRoot` 解析。

### P-035 · M3 `DropdownMenu` 默认取 `surfaceContainer`
自定义主题不覆盖就两个色系。显式传 `containerColor` / `tonalElevation = 0.dp` / 描边；菜单项显式 `itemColors`。

### P-036 · 设了 `Cancel` 的 `exec.Cmd` 必须用 `CommandContext` 创建
否则 `os/exec` 校验失败（后台任务全部起不来）。取消时手动 `cmd.Cancel()` 并以 Wait 返回为准。

### P-037 · 长生命周期输出要分别设预算
内存（128KiB 环形尾）、连接（WS 只推状态）、模型上下文（工具结果截断）三个消费者三份预算，不能共用全量数据。

### P-038 · 同一实体的两份数据用了两套键
`/api/providers/list` 给显示名，模型库给 `provider_id`+`provider_name` —— 按字符串拼接会重复。先归一身份键再合并。

### P-039 · Android 没有 Unicode 回退字体
含中文的 `\text{}` 会让整块公式渲染失败。修法：把 Noto Sans SC 子集内嵌进 `.so`、早于首次渲染设置 `RATEX_UNICODE_FONT`（字体查找结果被 `OnceLock` 缓存）。**别用壳侧改写源码去绕**（拆行内会破坏 `aligned/cases` 环境）。

### P-040 · JVM 不读 `http_proxy`
Gradle 走代理必须写 `systemProp.*` 到 `~/.gradle/gradle.properties`；发行版可从镜像预置到 wrapper 报错路径。

### P-041 · 引擎没有 Html 块类型
`Event::Html` 被当纯文本推进 paragraph。围栏形态走 `code_block` 的 `lang="html"`；裸 HTML 必须在**喂引擎之前**判定（P-049）。

### P-042 · 内核没有「系统提示词」字段
能力说明只能混进上行文本（与气泡文本分开）；内核把上行文本存进历史 → 回放时按 `INJECT_CAPABILITY_MARKER` 切掉。
**⚠️ 标记一个字都不能改**：旧历史里存的是旧标记，改了旧会话就会把整段提示词漏回气泡。

### P-043 · 内核 `modelTestReq` 字段名必须逐字对齐
`provider_id` / `model` / `key_source` / `key_name` / `key_value`。Go 的 `json.Decoder` **静默忽略未知字段** → 探测会退回当前生效模型的地址与密钥。前端必须显示 `key_from_active`。

### P-044 · 供应商身份用 id，显示名只是外观
模型库给 `provider_id`，`/api/providers/list` 只给显示名。以 id 为身份，去重按名字判（供应商库那份没有 id）。

### P-045 · `config.provider` 是协议族，不是供应商 id
取值只有 `anthropic | openai`（决定走哪种协议）。当前供应商要从**生效模型所属供应商**反查；模型库空 = 没有当前供应商，显示「未选择」。内核已给 `model_in_library` 信号。

### P-046 · 签名密钥不能放在会被清空的路径
固定密钥在仓库内 `app/keystore/codeforge.keystore`（口令 `codeforge`，**丢了装不了更新**）。签名方案要看**产物**：`apksigner verify --verbose`；配置写了全开 ≠ 真的全开（缺密钥会回落 debug，只有 v2）。

### P-047 · 改 Kotlin 包名要同步 JNI 符号并重编 `.so`
四处必须同步：`tools/openrender` 侧函数名（现已移出仓库）、`proguard-rules.pro` 的 keep、全部 `.kt` 的 package/import、重编 `.so`。验符号：`llvm-readelf -W --dyn-syms | grep Java_com_hxy_codeforge`。

### P-048 · `source/` 下的内核副本不是原仓库
它有独立 `.git` 与同名远端，**禁止在其内做任何 git 写操作**（add/commit/push/reset）。只允许 `status/log/diff/show`。

### P-049 · CommonMark 的 HTML 块在空行处结束
缩进 ≥4 空格的 HTML 行会变成 `code_block`，碎片在引擎提交时已丢失、拼不回原文。修法：`!streaming` 时先用 `looksLikeWholeHtmlDocument(raw)` 判**原文**，命中则直接挂 `HtmlBlockView`，不经过引擎。判定门槛要保守（认错会把正文里的一小段标签当整页）。

### P-050 · 触屏没有 hover
元素挑选不能靠 `mousemove` 记当前元素（永远 null）。`click`/`touchend` 按坐标现场取（`elementsFromPoint`，跳过覆盖层），`touchend` 坐标在 `changedTouches[0]`；矩形字段统一 `x/y/height`。

### P-051 · 探测命令带管道，退出码取的是最后一个命令
`gcc --version | head -1` 恒为 0 → 全被误判「已装」。probe 一律单条命令不带管道，重定向放整条管道之后。

### P-052 · 内核 frontmatter 解析器不支持 YAML 块标量
它是逐行 `strings.Cut(line, ":")`。内置技能 frontmatter 必须**扁平单行**；`name` 与目录名一致，`triggers` 逗号分隔。

### P-053 · 列表「能滚」和「装得下」是两件事
`take(4)` 截断会伪装成「后面补不出来」。用 `LazyColumn` + `heightIn(max)`，候选不截断（附件/元素芯片的 `take(4)` 是刻意显示上限，别一起改）。

### P-054 · 能力说明写窄了，模型就只会那一种手段
只讲「内嵌网页」+ 适用范围清单 → 模型把本该走原生通道的内容也包成网页（视频不做成播放器、做成页面）。
修法：**能力面写全**（正文/公式/图片/视频/音频/跳转标签/SVG/网页）+ **肯定式路由** + 网页约束条件化；不用禁令（禁令会把模型锚定到失败形态）。
配套：提示词里的示例必须能被**真实解析函数**认出（`CapabilityPromptTest` 直喂 `parseMediaJumpTag`）；`MEDIA_JUMP_TAG_REGEX` 末尾 `(?!\()` 挡住 Markdown 链接形态被误认。

### P-055 · 裸 `VideoView` 被内在尺寸反测，`MediaController` 是独立窗口
`AndroidView(factory = { VideoView })` 按 WRAP_CONTENT 测量、按视频分辨率定尺寸，外层 `height()` 无效；
`MediaController` 注册**独立 Dialog 窗口**，压不住、会盖住输入卡。
修法（`MessageBlocks.MessageVideoBlock`）：VideoView 装进显式 `MATCH_PARENT` 的 FrameLayout（容器 `clipChildren` 兜底）+ 控制条改 Compose 自绘（`AudioPlayGlyph` + `Slider`）+ 挂 onError/onCompletion。
推广：**`AndroidView.factory` 只执行一次**，闭包捕获的状态委托会过期 —— 监听器必须放 `update`，播放状态问 View 自己；`DisposableEffect` 的 key **不要放换源参数**（disposal 跑在 update 之后，会把新源杀停）。

### P-056 · 通知 action 不能依赖 ViewModel
审批 action 的执行环境是「进程活着、UI 栈可能死」。WS 用进程级 holder `LiveTransport.current`（`bind` 登记、`onCleared` 置 null 并撤通知）。
另外三条：`cancel(id)` **撤不掉带 tag 的通知**（tag+id 才是主键，批量走 `activeNotifications`）；`PendingIntent` 同 requestCode + `FLAG_UPDATE_CURRENT` 会互相覆盖（3 完成 / 4·5·6 审批 / 0·1 前台 / 2 停止 已占用）；`BroadcastReceiver` 里不能启 Activity。
`BroadcastReceiver` 缺失的布尔按**更安全的一侧**取默认（审批按「拒绝」）。

### P-057 · 重编 `.so` 前必须证明「源码谱系 ⊇ 现役产物 ∪ 历史版本」
现役或历史 `.so` 里的安卓专属适配若未回写上游，直接重编会静默丢功能（11-08 重编补了 `pkg/tasks` 与 `CODEFORGE_PORT`，但漏了 `312ccfe` 里的 `CF_EXEC_WRAPPER`、`CODEFORGE_DNS`、`resolvePath` 空工作区回退与 20MiB 无像素上限图片校验，导致 `cfrun` 容器包装失效、内核 DNS 打 `[::1]:53` 被拒）。
规则：重编 `libcodeforge.so` 前必须用字节级标记同时核验**全部**安卓侧契约符号：`CF_EXEC_WRAPPER`（`local.go`/`driver_mcp.go`/`tasks/manager.go` 三处）、`CODEFORGE_DNS`（`pkg/netdns`）、`CODEFORGE_PORT`/`PORT=%d`、`run_background`/`list_background`/`kill_background`/``/api/tasks``、`engagedPluginSection`/`@vuln_hunt`/`reverse_analysis`/`reverse_analysis_allow_modify`、`内置只读逆向工程能力`/`用户已显式开启并确认 5 秒免责协议`/`[二进制摘要 · ELF]`/`dex_inspector.py`/`elf_jni_scanner.py`、`每张图片不能超过20MiB`/`图片尺寸无效`、`title_custom`/`GenerateSessionTitle`/`SetAutoTitle`/`会话标题生成器`、`实时进度同步提醒`/`todoSyncReminder`，确认无误且 ELF `PT_LOAD` 对齐 ≥ `0x4000` 后再换入 `jniLibs`。

### P-058 · `History` 帧不能顺手清 `banner`
`ChatViewModel` 的 `banner` 同时承担「一次性提示」和「状态横幅」两种用途。`History` 分支原先置
`banner = null`（想清掉重连类错误），但 history 会在本机动作后几十毫秒内到达（内核连上/会话确立即推），
把刚弹出的「导入失败」「保存失败」一起抹掉 —— 实测导入坏包时错误提示 47ms 后消失，用户看到「点了没反应」。
修法：`History` 分支不再动 `banner`；一次性提示由 `ChatViewModel` init 的 banner 收集器转成系统 Toast 后立即 `dismissBanner()`（自绘 `ToastHost` 已删），
连接恢复的清理由 `connected = true/false` 两条分支负责。新增「本机动作立即提示」时不要往帧分支里塞清理逻辑。

### P-059 · 壁纸模式把 `Theme.background` 设成透明、`surface` 设成 `0.92f`
`Theme.backgroundScheme` 在启用壁纸时令 `background = Color.Transparent`、`surface` alpha 为 `0.92f`。
后果有二：① 用 `onBackground` 做胶囊底 + `background` 做前景色（如 `SessionPane.BottomBar` 的「新建对话」）会变成实黑胶囊、文字与图标完全隐身；② 弹层（`ModalBottomSheet`/`ModalDrawerSheet`）和全屏遮罩直接取 `background`/`surface` 会透出底层聊天内容，叠加 `fadeIn`/`fadeOut` 更会在过渡帧里双层叠字。
规则：前景色绝不直接复用 `colorScheme.background`（透明度 `< 1f` 时按底色亮度取反色）；全屏遮罩与弹层统一取 `surface.copy(alpha = 1f)`，全屏侧栏浮层走水平滑入滑出替代透明度渐变。

---

### P-060 · 表格竖线按整行高度绘制

表格每行按最高单元格定高，竖线画在撑满整行的单元格容器上，保证换行或空白单元格处也连续。所有行复用同一份列宽分配。

---

### P-061 · 行内高亮按字体高度绘制

正文行距大于字体高度时，按文本布局的选区确定高亮横向范围，按基线和字体度量限制纵向范围，保留正文行距。

### P-062 · Go 内核 MCP-HTTP 只读 text 内容、单次输出上限 32KB、readonly 拒绝远端工具

`pkg/tools/plugins/driver_mcphttp.go`（HTTP 90 秒超时）仅提取 `content[].type == "text"`，忽略 `type == "image"`；`pkg/tools/executor.go` 在 32KB 处截断工具返回值；`loader.go` 的 `RemoteTool` 未实现只读元数据，因此内核处于 `readonly` 权限模式时会直接拒绝 `phone.*`。做法：内嵌 MCP 工具只返回有界 JSON 文本（≤ 22KB），截图落工作区文件并由壳侧视觉分析返回摘要；开启 `@phone` 且处于 `readonly` 时在设置页提供一键切换提示。

### P-063 · Android 11+ 无障碍连续截图冷却（错误码 3）与受保护窗口（错误码 6）

`AccessibilityService.takeScreenshot` / `takeScreenshotOfWindow` 在 Android 11+ 强制约 1 秒最小间隔，紧邻两次调用（如先 `screenshot` 再 `screen_analyze`）会失败并返回 `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 3`；遇到 `FLAG_SECURE`（银行/支付密码界面）会返回 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 6`。做法：在 `PhoneObservationService.captureScreenshotBitmap` 记录 `lastScreenshotElapsedMs` 主动冷却 ≥ 1.1 秒并在错误码 3 时延迟退避重试一次，同时把错误码 1..6 翻译为明确中文提示。

---

## 版本锁定（不要随手升）

- Compose `1.9.5`；AGP `8.13.2` / Gradle `8.14.6` / Kotlin `2.4.21`（三者配套）
- OkHttp `4.12.0` / Coroutines `1.10.2`（升级要回归重连与转写）
- 无离线语音（Vosk 已移除，`NoOfflineVoiceTest` 守着）；语音只走云端识别（系统 `SpeechRecognizer` 已移除，见 P-060）
- R8 已启用（release），规则在 `app/proguard-rules.pro`；反混淆用 `mapping/release/mapping.txt`
- `targetSdk 28`（侧载定位，升前复核决策表，lint 已豁免 `ExpiredTargetSdkVersion`）；ABI 仅 `arm64-v8a`
- `libcodeforge.so` / `libopenrender.so` 均为预编译产物，源码在仓库外（见 §1）；OpenRender 钉上游
  `6f11851722772b1a18388364b20a613a0aa2a020`、`--features jni,ratex`；重编走私有材料目录，升上游要重跑 Rust 测试并核对 IR 键名（P-027）
- 图片附件不设像素上限（单张 20MiB、最多 4 张、单条消息总量 20MiB）
- 包名 `com.hxy.codeforge`（五处同步，P-047）；签名密钥 `app/keystore/codeforge.keystore`（P-046）

### P-060 · 事件折叠的纯逻辑放 `ChatStateFold.kt`，语音只剩云端
① `ChatViewModel.onEvent` 里「状态怎么变」写成 `ChatUiState` 进/出的纯函数放 `ui/ChatStateFold.kt`，副作用（通知、`transport`、`PhoneTaskController`、`planPending`）留在 ViewModel；新增事件分支优先复用/新增 fold 函数并补 `ChatEventFoldTest`，该文件不许 import Android 或单例。
② 系统 `SpeechRecognizer`（`VoiceInput.kt`）与「连续听写」已移除：语音只走云端（`CloudVoice`），没配置时提示去设置；旧目录树 `FileTreePanel.kt` 同批删除（确认无引用）。

### P-061 · 手机操控技能的坐标点击与经验沉淀
① 控件树抓不到的 App（微信、自绘画布、部分 WebView）走「截图 + 像素坐标 `ui_click(x,y,prefer_gesture)`」，坐标以 `screen_observe` 的窗口分辨率为准，技能里记录屏幕比例而非绝对像素；规则写在 `PhoneSkillDeployer.SKILL_MARKDOWN`（改动必须升 `SKILL_VERSION`，`PhonePolicyAndControlTest` 按常量断言）。
② 应用技能的自迭代走 `phone.app_skill(action=append)`：只追加到技能末尾「自动沉淀的经验」小节（`PhoneAppSkillStore.mergeExperience`：去重、30 条/200 字/16000 字上限；内置技能追加会在自定义目录生成同 id 副本，删除副本即还原），受「允许模型自动沉淀应用技能」开关约束；`task_control` 的 `complete`/`stop` 结果带 `reflect_hint` 提醒收尾反思；经验超 20 条返回 `consolidate_hint`，由模型 `get` 后 `save` 合并。

### P-062 · 双轨声明式交互 UI（原生 `ui` 围栏 + 可回传 SVG/HTML 桥）
① 原生交互围栏 `ui`/`widget` 由 `OpenRenderMessage` 路由到 `ui/chat/InteractiveUiBlock.kt`，支持 `choices`（single/multi/quiz）、`actions`（send/prefill）、`tabs`（方案对比）与 `form`（toggle/slider/select/text）；流式未闭合显示占位，解析失败回落代码块，状态通过 `LocalChatUiActions` 缓存防 `LazyColumn` 回收丢失。
② `PageBridge.SCRIPT` 提供 `window.__cf.send/prefill/toast` 及声明式属性 `data-cf-send` / `data-cf-prefill`（500ms 防连点 + `isTrusted` 校验）；`MessageSvgBlock` 仅在 `isInteractiveSvg` 为真时启用 JS 与桥接，静态 SVG 保持无 JS；`CapabilityPrompt.kt` 同步广告 `ui` 与 `data-cf-send`。

### P-063 · 手机操控一轮一授权护栏 + 按包名索引与行级精准自迭代
① 后续普通回合不再误入手机操控模式：`PhoneTaskController` 维护 `explicitPhoneTurn` / `turnCompleted` / `currentTurnPrompt` 与纯意图判定（`isExplicitPhoneTrigger` / `isPhoneControlLikelyNeeded`）；非 `@phone` 且无设备/应用操作意图的回合会在 `PhoneToolDispatcher.checkTurnAllowed` 直接拒绝 `phone.*`，`app_skill` 静默执行不亮跑马灯，`buildWireText` 在无关回合追加提示词护栏，`SKILL_VERSION` 升至 `7`（规则 0）。

### P-064 · 编辑历史消息禁止静默降级为追加发送，注入文本剥离必须覆盖所有匹配入口
① **所有展示、比对或回填内核原始用户文本的通道**（不仅是 `History` 回放，还包括 `checkpoints.editables`）必须先经过 `stripInjectedText`；否则带 `INJECT_CAPABILITY_MARKER` 的原文与剥离后气泡文本永远比不中，导致 `editBack` 为空并静默退化成 `enqueueSend` 直接追加。
② `requestEdit` 必须以消息在当前列表中的位置计算 `back`（其后 `MsgRole.User` 数量，`resolveEditBack`）为首选举据并记录 `editMessageId`；`send()` 命中 `editBack != null` 时先于 `running` 转向拦截走 `editUserMessage(buildWireText(...), back)` 并立即用 `truncateMessagesForEdit` 本地删掉后续对话，**绝不允许把「编辑回溯」静默降级为末尾追加或 `steer`**。
③ 原生 `ui` 围栏 `choices` 的点击仅切换高亮（`autoSend` 默认与实际行为恒为 `false`），允许自定义补充（`allow_custom`）与「填入输入框」；提交必须由底部开放按钮（块自带 `buttons`/`confirm_label` 或卡片末 `actions` 自动携带已选与表单摘要）触发。
② 按包名渐进式索引与确定性自学习：被动第 1 步（`screen_observe`/`screen_wait_change`/`app_manage`）在 `matched_app_skills` 暴露 `total_lines`；主动第 1 步用 `app_skill(action=index, id|package_name)` 获取章节与经验行号索引（`buildSkillIndex`）；主动第 2 步用 `get(start_line, end_line)` 按行切片读、`append(target_line|replaces)` 原地替换、`prune` 删除；`PhoneToolDispatcher` 按前台包名脱敏采集动作（`ui_input` 不落盘原文），回合收尾通过 `onTurnFlushing` 写入 `## 最近成功路径`（最多 3 条，新包按 `pkg-<package>` 自动建档）。

### P-065 · 聊天气泡内嵌 SVG `WebView` 必须 `MATCH_PARENT` 视口、`body>svg` 作用域隔离且支持嵌套 `<svg>` 配对
① `LazyColumn` 内的 SVG `WebView` 若未显式设置 `FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)` 与 `useWideViewPort = true`，易在首帧按 `WRAP_CONTENT` 测量塌缩或裁剪；同时 `WebView` 会拦截触摸事件，非交互 SVG 的全屏手势需叠加透明顶层可点击遮罩而非放在底层 `Box`。
② `buildSvgHtmlDocument` 中的尺寸 CSS 只能作用于 `body>svg`，绝不能写全局 `svg{width:100%!important;height:100%!important}`，否则架构图里嵌套的 `<svg>` 小图标会被拉爆铺满整画布；`normalizeSvgForRender` 需自动补齐缺失的 `xmlns="http://www.w3.org/2000/svg"` 与内联 `style="width:...;height:..."` 推导的 `viewBox`，`parseSvgRootDimensions` 用 `(?<![-\w])` 避开 `stroke-width` 误匹配。
③ `splitProseAroundBareSvg` 必须做 `<svg>`/`</svg>` 嵌套深度配对（`findMatchingSvgCloseEnd`），行内反引号扫描不得跨 `\n\n` 空行吞掉后文裸 `<svg>`，`looksLikeSvgMarkup` 须忽略尾部 `<!-- ... -->` XML 注释。

### P-066 · 表单 `select` 对象数组兼容、`Slider` 禁止压高度，SVG `WebView` 须非零尺寸延迟加载与禁外层圆角硬裁剪
① `InteractiveUiBlock` 表单 `select`/`enum`/`chips`/`radio`/`dropdown` 的 `options` 常由模型输出为 `{"id","label","value"}` 对象数组：禁止直接 `JSONArray.optString`（会把对象序列化成字面 JSON 文本），须按 `parseSelectOptions` 抽取显示名并同时支持用 `id`/`value`/`label` 匹配 `default`；`Slider` 不允许硬设 `.height(32.dp)` 压扁滑块，未显式传 `min`/`max` 时按 `default` 自动外扩区间。
② `MessageSvgBlock`/`FullscreenSvgViewer`/`LocalAttachmentThumb` 统一走 `SvgWebCanvas`：必须在 `wv.width > 0 && wv.height > 0` 后再调 `loadDataWithBaseURL`，全状态挂 `WebViewClient` + `postVisualStateCallback` 与 `OnLayoutChangeListener`/`OnAttachStateChangeListener` 唤醒重绘，补齐 `onRelease` 销毁 `WebView`，且外层不对包裹 `WebView` 的整卡做 `clip(RoundedCornerShape)`（避免硬件 `DrawFunctor` 在 `LazyColumn` 内空白）。
③ 对话内联 `MessageSvgBlock` 去顶栏/去边框/透明底直出融入正文流，底色切换与源码查看收口到 `FullscreenSvgViewer`（仅交互式 SVG 保留右上角轻量全屏角标）；深色模式下对无自有底色且使用深色线条的 SVG 才垫无框 `#F7F5EF` 衬底。

### P-067 · 退出杀死进程必须先 `START_NOT_STICKY` + 等待 `onDestroy` + 解除系统服务绑定并延后 `killProcess`
① `CoreService.onStartCommand` 返回 `START_NOT_STICKY`，并在 `appExiting` / `shuttingDown` 为真时拒拉起、跳过 `observeState` 通知推送与 `MainActivity.onStart` 自动重启；直接停服必须等待 `stopForeground(STOP_FOREGROUND_REMOVE)` + `stopSelf()` + `onDestroy()` 完成，并连带清理 `KernelProcess` 衍生子进程树。
② 开启了 `AccessibilityService`（`BIND_AUTO_CREATE`）或 `NotificationListenerService` 且与主进程同进程时，`killProcess` 会触发 `system_server` 立即重拉进程；退出须先调用 `PhoneNotificationService.requestUnbind()`（冷启再 `requestRebind`），对活跃的 `PhoneObservationService` 在设置页确认停用 `disableSelf()` 或保留。
③ `finishAndRemoveTask()` / `appTasks` 清理后须通过进程级 `Handler(Looper.getMainLooper()).postDelayed(..., 220L)` 延后调用 `Process.killProcess(myPid())`（不要依赖随 Activity 取消的 `viewModelScope`），留出主循环让 AMS 完成任务与服务销毁提交。

### P-068 · 界面多语言仅作用于 UI 展示，严禁污染协议常量、枚举定义与分类器，且 `remember` 需订阅语言态
① **仅 UI 展示翻译**：`CapabilityPrompt.kt`（P-042）、`ChatStateFold.kt`（P-060）、`BrowserModels.kt` / `PageBridge.kt` 协议标记、`Regex`/`contains`/`removePrefix`/`when` Markdown 围栏别名（`"图片"`/`"视频"`/`"音频"`）、错误与排队分类词（`"限流"`/`"排队"`/`"不能超过"`/`"正在压缩"`）、上行 AI 提示词与表单回传摘要，以及 `"新建会话"`/`"未归属供应商"`/`"无供应商"` 哨兵比较值均不得包裹 `tr(...)`，只在界面渲染点包裹 `tr(...)` / `trf(...)`；模板带变量一律用索引占位符 `{0}`、`{1}` 以兼容英/日/韩语序倒装。
② **枚举与常量保持纯数据 + 初始语言跟随系统**：`enum class` 构造参数与 `const val` 声明保持中文原值不引单测依赖，`AppSettings.language` 静态初值保持 `UiLanguage.ZH_CN`（保证纯 JVM 单测确定性），仅在 Android `AppSettings.init(context)` 中于 `KEY_UI_LANGUAGE` 未落盘时按系统默认 `Locale` 自动映射到中/日/韩或回落 English；凡 `remember(...)` 缓存本地化文案（问候语、`@` 候选、步骤摘要等）必须把 `AppSettings.language.value` 纳入 key。

### P-069 · `VpnService.protect()` 绝不能传刚 `new Socket()` 的未建 FD 套接字，且须处理旧连接 RST 与 QUIC 降级
① Android 上 `new Socket()` 尚未创建底层 Linux 文件描述符，直接调 `VpnService.protect(Socket())` 会因 FD 无效稳定返回 `false`，若失败直接回 `TCP_RST` 会导致整机开启 VPN 后所有 TCP 连接瞬间断网；必须改用 `SocketChannel.open().socket()`（UDP 用 `DatagramChannel.open().socket()`）先分配未绑定 OS FD，再在 `connect`/`bind` 前调用 `protect(sock)`。
② TUN 用户态 TCP 转发必须对无会话的非 SYN/RST 旧 Keep-Alive 包秒回 `TCP_RST`（避免应用干等 30~60s 超时）、在 `SYN-ACK` 带 MSS=1360（不带 Window Scale 保证窗口精确）、做接收窗口流控与 RTO/3-DupACK 重传、对 UDP:443 QUIC 回 ICMP Port Unreachable 促使客户端平滑切回 TCP HTTPS，并优先继承底层活跃网络 IPv4 DNS 再以 `223.5.5.5`/`119.29.29.29` 兜底。

### P-070 · Go 内核 `routeTool` 会在非 `@phone` 回合硬隐藏全部 `phone.*` 工具，非手机操控内置能力必须独立注册 MCP 前缀
① Go 内核 `pkg/agent/turn_route.go` 的 `routeTool` 会按前缀 `phone.` 拦截所有手机操控工具：当请求未传 `phone_tools` 且用户原文不含 `@phone` / `操控手机` / `手机操控` 时，全部 `phone.*` 工具都不会下发给模型；同时壳侧 `buildWireText` 也会在非手机操控回合追加「不要调用 `phone.*`」提醒。
② 因此内置只读流量分析等非 `@phone` 能力绝不能只挂在 `phone` 插件下：已在 `PhoneMcpServer` 暴露独立路径 `/mcp-traffic/<token>`，向内核常驻注册为 `traffic`（工具名 `traffic.net_traffic_inspect`，侧栏插件列表隐藏且禁删，不依赖 `@phone` 总开关），彻底避开 `phone.*` 门控并随时可用。

### P-071 · 流式增量必须先合帧再折叠，流式长文本必须分块排版
① 内核对上游每个 `text` / `reasoning` 分片各发一帧 WS（`pkg/agent/agent.go` 的 `emit` 不合帧，每秒几十上百条）。壳侧 `ChatViewModel.onEvent` 入口必须把 `Delta` / `Thinking` 攒进 `pendingStream`，按 `STREAM_BATCH_WINDOW_MS`（60ms）合并后再折叠（`mergeStreamBatch` 只合并**相邻同类**，类型边界不合并，「思考 → 工具 → 正文」顺序不变）；其余事件都是顺序屏障，处理前必须先 `flushStreamBatch()` —— 否则 `Idle` 先清掉 `streaming`，窗口里迟到的增量会另起一条永远「在流式」的消息。`stop()` 这类直接改写 `messages` 的本机动作同理，先落盘窗口。
② Compose `Text` 没有增量排版：`text` 变一个字就重建整段 `MultiParagraph`；套在 `verticalScroll` / `heightIn` 里时子节点拿到的高度约束是无限大，裁剪窗口外的行照样排版 —— 流式文本越长每帧越贵，一两万字时单帧就超 16ms 预算。流式文本一律按段落/块拆成 `LazyColumn` 条目（已完成的段落字符串实例不变 → 对应节点跳过，只组合视口内的条目），只有不再变化的静态文本才允许整段一个 `Text`。切段必须增量（`splitParagraphsIncremental`：前缀追加时复用上一版除末段外的全部段落），`remember(text) { text.split('\n') }` 会每帧全量重新分配。
③ 流式贴底用瞬时 `scrollToItem(哨兵)`（见 P-002），不要 `LaunchedEffect(text) { animateScrollTo(...) }`：spring 动画以 `text` 为 key 时每个增量都会把它取消重启，这块区域在整个流式期间永远处在滚动动画里。
守护：`ChatEventFoldTest`（合帧分组 / 合帧后折叠与逐帧折叠等价）、`StreamingParagraphSplitterTest`（切段与 `split('\n')` 逐项相等 + 前缀段落实例复用）。

### P-072 · 显示规则不许两端各写一份：链接协议 / 工具文案 / 输出截断必须共用跨端契约夹具
① 网页端（CodeForge-GO 的 `web/dist/`）与本壳曾各写一份链接协议判定、工具文案、后台任务输出截断与围栏别名。重复已经造成三处实际分叉：本壳 `edit_image` 的文案与网页端不一致；本壳后台输出尾部截断落在行中间时留下半行；本壳 `countArrayItems` 只认对象与字符串，`tasks:[1,2,3]` 被数成 0 而网页端按数组长度数 —— 同一句话在两端显示不同。
② 现在由一份夹具加两端各自的实现守住：夹具在网页端 `web/test/fixtures/display-parity.json`，本壳副本 `app/src/test/resources/display-parity.json`（**必须逐字相同**）；实现是网页端 `web/dist/display-contract.js` + `ui.js` 与本壳 `ui/chat/DisplayContract.kt` + `ToolLabels.kt`。改规则先改夹具，再同步两端实现与两端夹具副本，两端各有一条测试跑同一份夹具（`display_parity.test.js` / `DisplayParityTest`）。**只改一边就是这次要消灭的重复实现。**
③ 两端有意不同的地方（壳侧放行自定义协议给手机操控深链、网页端只认基础白名单）必须写进夹具的 `platform_extra`，不许默默分叉。挂链接前一律先过协议判定：`javascript:` / `data:` / `intent:` / `content:` 等会让模型输出变成可执行入口；单字符「协议」是 Windows 盘符（`C:\x`），不是协议，不挂链接。
守护：`DisplayParityTest`（链接协议逐条 / 围栏别名 / 输出尾部 / 工具文案全表）、`AppI18nTest`（新增词条四语齐备）。
