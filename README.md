<div align="center">

<img src="docs/images/logo.png" width="96" height="96" alt="Gaaa漫画 · Gamanga Logo" />

# Gaaa漫画 · Gamanga

**面向 Windows 的现代化桌面漫画阅读器**

支持多源并行搜索、本地 8 种格式书库与 Komga/Kavita/OPDS、AI 漫画翻译（含本地 Rust OCR + 智能擦除）、2× AI 漫画超分辨率、沉浸式多开阅读器与 WebDAV 双向合并同步

[![Release](https://img.shields.io/github/v/release/kysl2333/gamanga?label=Release&color=0A84FF&style=flat-square)](https://github.com/kysl2333/gamanga/releases/tag/v1.4.0)
[![Platform](https://img.shields.io/badge/Platform-Windows%2010%2F11%20x64-0078D6?style=flat-square&logo=windows)](https://github.com/kysl2333/gamanga/releases/tag/v1.4.0)
[![Tech](https://img.shields.io/badge/Kotlin%20%2B%20Compose%20%2B%20Rust-JDK%2021-7F52FF?style=flat-square&logo=kotlin)](#技术栈与从源码构建)
[![License](https://img.shields.io/badge/License-Apache%202.0-34C759?style=flat-square)](LICENSE)

[下载 v1.4.0](https://github.com/kysl2333/gamanga/releases/tag/v1.4.0) · [功能亮点](#核心功能) · [更新日志](CHANGELOG.md) · [使用注意](#使用注意) · [从源码构建](#技术栈与从源码构建)

</div>

> 本程序不提供、托管或分发任何漫画内容。在线内容均由第三方站点提供，版权归各权利人所有；本地内容由用户自行导入管理。

---

## 界面预览

| 书架与分类管理 | 发现与 Bangumi 推荐 |
| :---: | :---: |
| ![书架](docs/images/shelf.png) | ![发现](docs/images/discover.jpg) |

---

## 核心功能

### 书架、分类与更新流
- **堆叠动效多维分类**：支持创建和管理自定义分类，顶部筛选胶囊支持堆叠展开弹簧动效、右键单本归类与多选批量归类，底部卡片展示漫画源名称。
- **独立「更新流」时间线**：章节刷新发现新话后按「今天 / 昨天 / 更早」分组展示，附带未读更新绿点，支持点卡进详情或直接开读。
- **多源并发搜索与话卷分离**：并行搜索多个在线图源与本地源，支持持久化搜索历史、首屏折叠收敛、书名一键复制与切页保活；同一作品的「话」与「卷」支持滑动开关独立切换，全详情页均支持点击封面全屏高清预览。
- **Bangumi 发现与账号联动**：按标签筛选或随机浏览 Bangumi 漫画推荐（支持多镜像自动测速排序），详情页标题旁一键跳转 Bangumi 搜索，绑定账号后可同步收藏与阅读状态。

### AI 漫画翻译、本地 OCR 与 2× 漫画超分辨率（v1.4 新增）
- **统一阅读器「AI 工具」面板**：阅读器底栏常驻「AI」按钮（支持收起为跟手拖动悬浮球），分段整合 **超分辨率** 与 **AI 漫画翻译**，两者可独立使用。
- **AI 漫画翻译（B 站免费翻译 & 多家 OpenAI 兼容 API）**：
  - 支持「免费翻译（B 站 `Index-Translate`）」与「AI API 接口翻译」（内置 OpenAI、小米 MiMo、Google Gemini、DeepSeek、通义千问、硅基流动与自定义预设，一键自动获取模型，API Key 经 Windows DPAPI 加密保护）。
  - 支持 **SSE 流式思考/输出**（思考强度支持 `关 / 低 / 中 / 高`，默认「关」）、**持续翻译**、**提前预译下一屏**、多页框选翻译、自动忽略气泡外手绘拟声词，以及 **左键按住译文气泡透视原文**。
- **本地 Rust OCR + LaMa 智能擦除引擎（进程内 DLL · DirectML GPU + CPU）**：
  - 进程内 `gamanga_ai_core.dll` 零子进程架构（配合 GPU 驱动崩溃自动降级 CPU 熔断保护），内置轻快气泡检测 + PP-OCRv6 小型多语识别（中/日/英等 50 语），并可按需扩展高精度 Hayai-OCR v2.7、均衡气泡检测与 `LaMa-Manga INT8` 像素级背景擦除。
- **2× AI 漫画超分辨率（轻量 SPAN 2× / 高精度 Real-CUGAN 2×）**：
  - DirectML GPU 亚秒级推理（兼容自动回落 CPU），原图即刻展示、停留防抖后后台渐进式 2× 无缝替换，快滑自动取消不占算力；内置有界内存池与空闲自动释放。

### 沉浸式独立阅读器
- **多窗口独立阅读与画面控制**：支持独立窗口多开、中心单击瞬显菜单 / 双击非置顶全屏、**画面四向旋转（`0° / 90° / 180° / 270°`，快捷键 `R`）**、**手动四向切白边**（`0%–20%` 含上下/左右联动锁）及单本独立阅读设置记忆。
- **灵活排版与条漫增强**：
  - 支持 **条漫 / 单页 / 双页** 阅读（双页无隙拼接 + 智能跨页检测 + 首页单页偏移），支持竖长条与大页数切片 PDF 条漫自动识别与一键撤回。
  - 话末无缝拼接下一话瀑布流、真时步进平滑自动滚动（兼容高刷屏与超分，40–600 px/s 可调、空格暂停），进度条支持缓存缩略图气泡与条漫点击直达。
- **纸质护眼与效率工具**：
  - 内置阅读底色（护眼灰 / 纯黑 / 暖纸 / 白色）、**程序化无缝纸质纤维纹理护眼滤镜**、反色与亮度/对比度调节。
  - 支持 **右键按住 2.2× 局部放大镜**、**页内书签**（目录/书签双页签）、**一键无损原图截图** 与 **自定义快捷键录制**。

### 本地 8 格式书库浏览器与自建书库协议（v1.4 升级）
- **8 种本地格式流式直读**：支持本机文件夹、**`.cbz` / `.zip` / `.cbr` / `.rar`（含 RAR5）/ `.cb7` / `.7z` / `.pdf` / `.epub`** 流式按需读图（零临时解压目录，PDF 受控 LRU 句柄复用且关闭阅读器自动释放文件锁）以及 **SMB / UNC 网络共享**。
- **独立「书库浏览器」窗口**：支持打开后静默增量扫描、拖拽导入、筛选排序、源文件失踪标示与无损重定位、忽略清单与可选移至回收站；自动解析 `ComicInfo.xml` 与 EPUB 元数据。
- **Komga / Kavita / OPDS 自建书库**：支持配置多个自建远端书库，顶栏一键切换浏览、子书库筛选、远端搜索、自定义封面与一键入架；离线下载支持断点续传、无损导出 `.cbz` 与一键转存。

### 模块化设置、网络同步与桌面体验
- **7 项 4 组设置页与行级全文搜索**：重构设置侧栏、统一可折叠卡片与 `?` 帮助气泡（注明首次启动默认状态），搜索框支持直达 20 项子配置并自动展开高亮；「源站与网络」内置健康状态灯与一键自检。
- **安全请求限制、分源独立代理与配额同步**：支持分源限速与独立代理策略、Komiic 站方当日配额校准与预警。
- **WebDAV 双向合并同步 & Mihon 备份导入**：支持本机与 WebDAV 双向合并同步及 `.tachibk` 备份导入。
- **桌面级细节**：支持 **常驻系统托盘**、**单实例守护唤醒**、统一纯英文插件目录（`PluginPaths`）、在线阅读 L2 磁盘缓存、应用内检查更新与一键导出脱敏诊断包。

---

## 下载与运行

当前最新版本为 **[v1.4.0](https://github.com/kysl2333/gamanga/releases/tag/v1.4.0)**，适用于 **Windows 10 / 11 (x64)**。两种绿色免安装 ZIP 均自带精简 Java 运行时，解压后运行 `Gamanga\Gamanga.exe` 即可使用。

| 发行包 | 下载大小 | 内置组件与插件 | 适用场景 |
| --- | :---: | --- | --- |
| **轻量版** `Gamanga-1.4.0-windows-x64-slim.zip` | 约 112 MB | **不含任何插件**（浏览器内核、本地 OCR、超分均按需下载） | 体积最小、纯阅读/在线使用、或复用本机已有插件目录 |
| **全量版** `Gamanga-1.4.0-windows-x64-full.zip` | 约 330 MB | **内置浏览器内核（JCEF）+ AI 推理底座（DirectML/CPU）+ 最轻量 OCR（轻快气泡检测 + PP-OCRv6 小型）+ 最轻量超分（SPAN 2×）** | **推荐开箱即用**，免去首次下载浏览器内核与本地 AI 基础包 |

### 安装与升级提示
- **中文路径兼容**：若解压目录包含非 ASCII 字符，全量版会自动将随包浏览器内核与 AI 插件补齐/迁移至纯 ASCII 插件目录（默认 `%LOCALAPPDATA%\Gamanga\plugins`，可在设置「AI 与插件」与「书库与存储」中管理）。
- **覆盖升级**：升级前请先彻底退出程序（包括系统托盘图标），替换新版的 `app\` 与 `runtime\` 目录即可保留全部用户数据。

---

## 使用注意

- **拷贝漫画**：已内置请求节流与异常保护；短时间内高频刷新或大批量下载仍可能触发站点限流，遇到异常提示时请暂停批量操作。
- **MangaBZ**：部分网络环境无法直连，可在设置「源站与网络」中配置全局或按源独立代理。
- **网页登录（拷贝漫画、Komiic）**：遇到需要登录或验证的页面时，可在内置浏览器完成登录，登录态仅保存在本机。
- **Komiic 配额**：站点对每日阅读图片数有限额，可在设置「源站与网络」中查看当日消耗并按账号等级调整预警阈值。

---

## 数据位置与备份

- **用户数据目录**：`%LOCALAPPDATA%\Gamanga\` 保存 SQLite 书库、图源配置、封面缓存、在线阅读临时缓存、日志与默认下载目录（可在设置中修改自定义下载路径、书库浏览器根目录与截图保存路径）。
- **凭据安全**：推荐页设置、自建书库协议密钥/密码与账号凭据存储在本地，敏感凭据使用 **Windows DPAPI** 加密保护。
- **升级与清理**：解压升级默认保留全部数据；彻底移除程序或执行「清除所有数据」前，建议先通过本地备份或 WebDAV 备份书架与阅读进度。

---

## 技术栈与从源码构建

| 层次 | 主要组件 |
| --- | --- |
| **界面与桌面框架** | Kotlin · Compose Multiplatform (Desktop) · Skiko / Skia · JNA |
| **本地 AI 推理引擎** | Rust (`cdylib`) · ONNX Runtime · DirectML GPU / CPU |
| **数据与存储** | SQLDelight · SQLite (WAL) · kotlinx.serialization · WebDAV · PDFBox / junrar / Commons Compress |
| **内嵌浏览器** | JCEF (Chromium Embedded Framework) |

### 构建命令

需要 **JDK 21**，在项目根目录执行：

```powershell
# 仅编译桌面端
.\gradlew.bat :app:compileKotlinDesktop

# 运行单元测试
.\gradlew.bat :app:desktopTest

# 生成 Windows 本地分发包（jpackage app-image）
.\gradlew.bat :app:createDistributable
```

> 若本地工程位于包含非 ASCII 字符的路径，可通过 `-Pgamanga.buildDir=D:/gamanga-build` 指定纯 ASCII 构建输出目录。

---

## 许可与署名

本项目采用 **Apache License 2.0** 开源许可。任何再分发（含修改版）均须遵守许可条文并保留归属声明；许可证不授予项目名称（`Gamanga` / `Gaaa漫画`）与图标的商标使用权，衍生版本请清晰区分来源与标识。

- 完整许可与第三方组件归属见：[LICENSE](LICENSE) · [NOTICE](NOTICE)
- 版本变更详情见：[CHANGELOG.md](CHANGELOG.md)

本程序不包含也不托管任何第三方漫画内容。使用者应遵守所访问站点的服务条款及所在地区适用的法律法规。
