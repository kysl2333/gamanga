# 更新日志

## [Unreleased]

> **全新插件化架构起点（版本号待定，当前开发占位 `0.1.0-dev`）**：Gamanga 全面转向 **「零内置第三方源 + Rust 三核原生驱动 + JDK 25 Panama FFM + 开放 JS 插件生态」** 架构。下文汇总了本项目当前版本已完整打磨落地的核心里程碑与实测性能成果。

---

## 核心里程碑与演进总览

### 🧩 1. 开放 JS 插件生态与发现体验
- **Rust QuickJS-NG 插件沙箱核（`gamanga_plugin_core.dll` ABI v2）**：进程内安全运行隔离的 JavaScript 源插件，内建 `wreq`（BoringSSL / Chrome TLS 指纹）、`hickory-resolver`、原子 SSRF DNS 绑定、SOCKS5 远端解析、LRU 连接池与插件内 `Promise.all` 并发闭环。
- **Venera 兼容与扩展超集协议**：支持 `explore` / `category` / `ranking` / `discover` 超集发现协议、`search.optionList` 高级筛选、游标分页、多分组章节隔离、通用 `onResponse` 解密与 `VirtualImage` 图像反混淆管线（零磁盘 `GRGB` 直通渲染）。
- **Bento 发现页与全生命周期管理**：采用便当盒精选策展风发现页（跨源总览 / 单源分类与榜单 / 失败封面单卡重试 / 封面后台预热），支持多仓库订阅、启动自动检查插件更新、原位保序一键更新与统一插件存放目录。
- **隔离账号与安全存储**：支持密码 / Cookie / 多域网页登录闭环（`PluginCookieJar` RFC 6265 路径隔离、公共后缀域防护与 `HttpOnly` 边界）；宿主私有 KV 与凭据均经 Windows DPAPI 透明加密落盘。

### ⚡ 2. Rust 三核引擎与 JDK 25 Panama FFM（零 JNA）

| 核心场景 | 演进前（纯 JVM / 子进程 / JNA） | Rust 三核 + JDK 25 FFM 后 | 实测提升 |
| --- | --- | --- | --- |
| 🔐 Windows DPAPI 凭据加解密往返 | PowerShell 子进程调用约 `509.4 ms` | Rust 原生 `CryptProtectData` / `UnprotectData` `0.555 ms` | **提速约 917×**，凭据用完即清零 |
| 🌐 SMB 网络映射盘枚举 | `net use` 子进程约 `31.2 ms`（易受代码页乱码影响） | Rust 原生 `WNetOpenEnumW` `2.164 ms` | **提速约 14×**，与系统语言无关 |
| ✨ DirectML GPU 2× 超分（800×1200→1600×2400） | 落盘临时 PNG 交换 + 重复解码 | ABI v4 零磁盘内存缓冲直传热态 `229.2 ms`（FFI `0.297 µs/次`） | **提速约 14%**，单页省 `8.28 MB` 磁盘 I/O |
| 🧠 GPU 超分显存峰值（RTX 4070 Ti） | 动态切块致显存持续爬升 | 固定切块 + 边缘内滑镜像填充：SPAN `+765 MiB` / Real-CUGAN `+1,549 MiB` | **显存降 68% / 75.2%**，全程零增长 |
| 📂 本地 / 局域网漫画详情二次打开 | 每次重扫目录与归档 | `(path, mtime, size)` 512 项 LRU + 零解包变更检测 | **`<10 ms` 秒开** |
| 📦 归档 / WebDAV / 图像解码 | 逐项寻道或整包下载 | ZIP Central Directory 零寻道 + 7z 48 MiB 固实前瞻早停 + WebDAV Range 随机直读 + 纯 Rust JXL / AVIF 解码 | 远端大包免整包秒开、大幅降低内存与等待 |

- **三核协同职责**：
  - `gamanga_ai_core.dll`（ABI v4）：ONNX Runtime（DirectML / WebGPU / NV TensorRT RTX / CPU）、DXGI 1.6 显存与核显检测、异步取消、气泡检测、OCR、LaMa 修复、超分与 RF-DETR 分镜检测。
  - `gamanga_archive_core.dll`（ABI v6）：PDFium 单线程原生渲染、ZIP/CBZ/EPUB/7z 流式归档与 CBZ 打包、WebDAV HTTP Range 块 LRU 随机直读与流式 XML 解析、Win32 `FindFirstFileExW` + `blake3` 增量目录扫描、纯 Rust `jxl-oxide` / `avif-parse`+`rav1d`+`yuv` 解码及流式 JPEG/PNG 条带缩放与反混淆。
  - `gamanga_plugin_core.dll`（ABI v2）：QuickJS-NG 隔离沙箱、`wreq` 原生网络核、Range 206 续传下载、HTML/CSS 选择器解析、RSA/AES-CFB/OFB/GBK 编解码与原生像素解扰。
- **Eclipse Temurin JDK 25 LTS 零 JNA**：彻底移除 `jna-platform`，启用 `-XX:+UseCompactObjectHeaders`，打包精简运行时内建 `jdk.charsets` 全面兼容 GBK 压缩包与中文路径。

### 📚 3. 全栈本地 8 格式与自建书库体系
- **纯本地看书模式**：一键彻底隔离全部在线功能、跳过浏览器预热与网络自检，轻量直开书架、本地书库与局域网离线下载。
- **多格式流式直读与挂载**：原生支持文件夹、`.cbz`/`.zip`/`.cbr`/`.rar`（含 RAR5）/`.cb7`/`.7z`/`.pdf`/`.epub`/`.jxl`/`.avif`（含 2 层嵌套归档与目录穿透）、SMB 共享与 **WebDAV 三态目录挂载**（远端归档 Range 直读秒开）。
- **本地多单行本无损聚合**：将零散单行本按卷聚合为单部合订本统一阅读，支持可逆拆分并写回已读与进度，零磁盘与远端原文件改动。
- **自建书库协议**：完整接入 **Komga / Kavita / OPDS**（含 JWT 自动重登、统一离线下载队列与无损 `.cbz` 导出）。
- **四层书库组织与效率检索**：独立解耦 **收藏 / 分类 / 多维标签 / 动态智能合集**，支持拖拽封面快速归类、多音字拼音首字母混排搜索、元数据覆盖编辑（不改原文件）、扫描通配符/正则忽略规则与 Windows `FILE_TREE` 单句柄根目录实时监听。

### 🤖 4. AI 视觉、翻译、超分与沉浸式阅读器
- **AI 漫画翻译与专业竖排排版**：支持免 Key 免费模式与 OpenAI / Gemini / DeepSeek / MiMo / 通义千问 / 硅基流动 / 自定义 API；提供当前页优先双页同译、自动竖排/横排气泡排版（竖排标点/避头点/纵中横）、思考强度调节、框选翻译、左键透视原文、阅读器内独立 **术语词表（Glossary）** 弹窗（单条/批量/就地编辑与按页精准注入）。
- **PP-OCRv6 + LaMa 精准文字行擦除**：纯白气泡边界保护泛洪零耗时填充，网点底与彩漫复用 PP-OCRv6 文字行掩码调用 LaMa FP16 GPU 精准擦除，不模糊周围原画。
- **2 档 2× 超分辨率与核显防 TDR 保护**：内置 **轻量（ArtCNN 2×）** 与 **高精度（Real-CUGAN v3 2×）**；锁外后处理与黑白单通道直出、BT.709/BT.601 色彩锚定，适配 AMD/Intel 核显 UMA 探测、动态切块、过载冷却与自动串行温和预取保护，并支持渲染期 SkSL GPU 9 抽头自适应抗摩尔纹着色器。
- **AI 分镜导览（Guided View）**：按需下载 RF-DETR 漫画分格检测模型（未装时回退轮廓与沟槽切分），支持递归 XY-Cut/拓扑阅读序、周边暗化、进页先看整页与逐格平滑聚焦。
- **沉浸式操控与多开阅读器**：条漫 / 单页 / 双页无隙拼接、单页临时偏移与中缝连续滑块、全模式 `Ctrl+滚轮` / 侧滚轮光标锚点丝滑缩放与缩放后防误翻页保护、四向旋转、手动四向切白边、护眼滤镜、右键手势（放大镜 / 按住缩放 / 关闭）、底栏 HUD 定制、自动隐藏光标、超 150 话目录分段与 Windows `.cbz/.cbr/.cb7` 文件关联直开（不抢占 `.pdf`）。

### 🎨 5. 双模式主题、阅读统计与桌面体验
- **双模式 5 套主题与全局减弱动效**：内置晴空蓝、樱花粉、薄荷绿、纯白 4 套亮色主题与标准深色模式，实时联动 Windows 深浅色与标题栏外观；三态减弱动效覆盖全应用。
- **阅读统计中心**：按日×作品记录与防挂机纯状态机计时（空闲自动暂停、跨午夜切分、双端 `MAX` 幂等合并），支持「全局 / 本地与局域网 / 线上源」三模式、四维度图表与热力日历；已移除作品仍保留标题与封面快照。
- **工作台细节**：顶部可拖拽灵动 AI 悬浮条、可自由排序与显隐的底部 Dock、Bangumi 独立推荐与分页评论、统一版心与 9 分类可搜索设置页、大图预览光标缩放及常驻系统托盘。

### 🛡️ 6. 安全边界、数据完整性与跨端兼容
- **全仓多轮安全、并发与内存审计加固**：收紧文件路径/迁库/符号链接边界、下载归属登记、SSRF 防护与重定向降级拦截、跨源认证头剥离、真实 SOCKS5 代理、SQLite 连接级 `PRAGMA` / WAL 与坏库恢复、JCEF 串行销毁与渲染后端三态回退（`自动 / OpenGL / 软件渲染`）。
- **Schema `v19` 备份与 WebDAV 双向合并**：完整备份含 `manifest.json` SHA-256 校验与 64 MiB 解压防炸弹保护；WebDAV 同步支持条件 `PUT` / 墓碑防复活 / 时钟偏移钳制，并默认排除本机硬盘漫画防跨设备污染；支持脱敏纯配置 JSON 迁移。
- **Mihon / SY / Komikku `.tachibk` 兼容导入**：重构 Protobuf 解码（小端定长、卷话隔离、分部回退、缓存预览与低分拒盲选）。
- **脱敏诊断导出与隐私守卫**：一键导出不含凭据、Cookie 与本机路径的 V2 诊断包（含三核与 JCEF 状态体检），配合自动化注释卫生与隐私扫描门禁。
