<div align="center">

<img src="docs/images/logo.png" width="104" height="104" alt="Gaaa漫画 · Gamanga Logo" />

# Gaaa漫画 · Gamanga

**面向 Windows 的现代化桌面漫画阅读器 · 全链路 DirectML GPU 加速**

集多源并行搜索、本地 8 格式书库与 Komga/Kavita/OPDS、**AI 漫画翻译（本地 Rust OCR + LaMa GPU 智能擦除）**、**2× 双模型漫画超分辨率**、沉浸式多开阅读器与 WebDAV 双向合并同步于一身

<p>
  <a href="https://github.com/kysl2333/gamanga/releases/tag/v1.4.1"><img src="https://img.shields.io/github/v/release/kysl2333/gamanga?label=Release&color=0A84FF&style=for-the-badge" alt="Release" /></a>
  <a href="https://github.com/kysl2333/gamanga/releases/tag/v1.4.1"><img src="https://img.shields.io/badge/Windows-10%20%2F%2011%20x64-0078D6?style=for-the-badge&logo=windows" alt="Windows x64" /></a>
  <a href="#技术栈与从源码构建"><img src="https://img.shields.io/badge/Kotlin%20%2B%20Compose%20%2B%20Rust-JDK%2021-7F52FF?style=for-the-badge&logo=kotlin" alt="Tech Stack" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-34C759?style=for-the-badge" alt="License" /></a>
</p>

[立即下载 v1.4.1](https://github.com/kysl2333/gamanga/releases/tag/v1.4.1) · [界面与效果预览](#界面与效果预览) · [核心功能](#核心功能) · [发行包对比](#下载与运行) · [更新日志](CHANGELOG.md) · [从源码构建](#技术栈与从源码构建)

</div>

> **免责声明**：本程序不提供、托管或分发任何漫画内容。在线内容均由第三方站点提供，版权归各权利人所有；本地内容由用户自行导入管理。

---

## 界面与效果预览

### 1. 书架、发现与独立书库浏览器

| 书架与堆叠分类 | 发现与 Bangumi 推荐 |
| :---: | :---: |
| ![书架与分类](docs/images/shelf.png) | ![发现与推荐](docs/images/discover.jpg) |

<div align="center">
  <img src="docs/images/library-browser.jpg" width="92%" alt="书库浏览器（本地 8 格式与 Komga/Kavita/OPDS）" />
  <br />
  <sub><b>独立「书库浏览器」窗口</b>：本地文件夹 / CBZ / CBR / CB7 / PDF / EPUB 与 Komga / Kavita / OPDS 一键切换，支持拖拽导入、增量扫描与智能归类</sub>
</div>

### 2. 2× AI 漫画超分辨率（Real-CUGAN v3 高精度对比）

| 超分前（原图） | 开启高精度超分后（Real-CUGAN v3 2× · DirectML GPU） |
| :---: | :---: |
| ![超分前](docs/images/upscale-before.jpg) | ![高精度超分后](docs/images/upscale-after.jpg) |

> 线稿边缘、网点细节与小字清晰度显著增强；采用后台渐进式 2× 无缝替换，原图零等待即刻呈现，快速翻页自动取消不占算力。

### 3. 高精度超分 + 实时 AI 漫画翻译 + 智能擦除

<div align="center">
  <img src="docs/images/ai-translate-upscale.jpg" width="96%" alt="双页高精度超分与实时 AI 漫画翻译效果" />
  <br />
  <sub><b>双页同步 AI 翻译 + 高精度超分</b>：本地 Rust DirectML GPU 气泡检测 + PP-OCRv6 + LaMa FP16 GPU 彩底擦除，原位自动排版并支持左键按住透视原文</sub>
</div>

---

## 核心功能一览

| 模块 | 核心特性 |
| :--- | :--- |
| **AI 漫画翻译** | 支持 **B 站免费翻译** 与 **多家 OpenAI 兼容 API**（OpenAI / MiMo / Gemini / DeepSeek / 通义千问 / 硅基流动 / 自定义），支持 SSE 流式输出、双页同译、框选翻译、持续翻译、提前预译下一屏与左键按住透视原文 |
| **本地 Rust GPU 引擎** | 进程内 `gamanga_ai_core.dll` 零子进程架构（DirectML 全显卡硬件加速 + 驱动异常 CPU 安全模式熔断），全 4 模型（气泡检测 GPU 版 + PP-OCRv6 + 矩阵版 LaMa FP16 GPU 擦除）均原生运行于 GPU |
| **2× AI 漫画超分辨率** | 内置 **轻量（SPAN 2×）** 与 **高精度（Real-CUGAN v3 2×）** 双模型，跨本记忆档位、支持低清 PDF 切片条漫强制超分、有界内存池与空闲自动释放 |
| **沉浸式多开阅读器** | 条漫 / 单页 / 双页无隙拼接、四向旋转（`R`）、手动四向切白边、纸质纤维护眼滤镜、右键 2.2× 放大镜、真时步进自动滚动、页内书签与一键无损截图 |
| **本地 8 格式 & 自建书库** | 文件夹 / `.cbz` / `.zip` / `.cbr` / `.rar`（含 RAR5）/ `.cb7` / `.7z` / `.pdf` / `.epub` 流式直读（含 SMB 共享）+ **Komga / Kavita / OPDS** 远端书库一键切换与离线无损导出 `.cbz` |
| **书架、同步与桌面体验** | 堆叠动效多维分类、更新流时间线、Bangumi 多镜像测速与账号联动、WebDAV 双向合并同步、Mihon `.tachibk` 备份导入、常驻系统托盘、单实例守护与全设置行级搜索 |

---

## 详细功能亮点

### AI 漫画翻译、本地 OCR 与 2× 超分辨率
- **阅读器统一「AI 工具」面板**：底栏常驻「AI」入口（可收起为跟手拖动悬浮球），独立滚轮承载 **AI 漫画翻译（上）** 与 **AI 超分辨率（下）**；点击关闭按钮仅暂停翻译，保留当前超分状态。
- **全链路 DirectML GPU 加速（兼容 NVIDIA / AMD / Intel 核显）**：
  - 基础三件套（气泡检测 `detector_int8.onnx` + `PP-OCRv6_det_small` + `PP-OCRv6_rec_small`）随全量版开箱即用，实机热态单页仅需约 260 ms。
  - 可选扩展 **智能背景擦除（矩阵版 `LaMa FP16 GPU`）** 在设置页按需下载，纯白气泡走 0ms 椭圆快路径、彩底/网点/框外压图文字由 GPU 执行像素级背景修复。
- **双模型 2× 漫画超分**：同时内置轻量 `SPAN 2×` 与高精度 `Real-CUGAN v3 2×`，支持跨作品继承开启状态与档位，并在低清切片条漫触发高分上限提示时支持二次确认强制超分。

### 沉浸式独立阅读器
- **灵活排版与条漫增强**：支持条漫 / 单页 / 双页（无隙拼接 + 智能跨页检测 + 首页单页偏移），自动识别竖长条与大页数切片 PDF 条漫并支持一键撤回；支持话末无缝拼接下一话与恒速平滑自动滚动（40–600 px/s 可调、空格暂停）。
- **画面控制与护眼**：支持 `0° / 90° / 180° / 270°` 四向旋转（单本记忆）、手动四向切白边（`0%–20%` 含上下/左右联动锁）、护眼灰/纯黑/暖纸/白底色、程序化无缝纸质纤维纹理护眼滤镜、反色与亮度/对比度微调。
- **效率工具**：中心单击瞬显菜单 / 双击非置顶全屏、右键按住 2.2× 局部放大镜、进度条本地缩略图气泡、页内书签、一键无损原图截图与自定义快捷键录制。

### 本地 8 格式书库浏览器与自建书库协议
- **零临时解压流式直读**：支持本机文件夹、`.cbz` / `.zip` / `.cbr` / `.rar`（含 RAR5）/ `.cb7` / `.7z` / `.pdf` / `.epub` 与 SMB / UNC 网络共享，受控 PDF 句柄复用且关闭阅读器自动释放文件锁。
- **Komga / Kavita / OPDS 接入**：在独立「书库浏览器」窗口顶栏一键切换本地与远端自建书库，支持子书库筛选、远端搜索、自定义封面、一键入架与离线无损导出 `.cbz`。

### 书架、联网与数据安全
- **书架与 Bangumi 联动**：堆叠弹簧动效多维分类、按日分组「更新流」时间线、多源并行搜索与话卷分离；Bangumi 推荐与镜像探测全面跟随全局代理并支持 502/503 瞬态重试。
- **模块化设置与隐私保护**：7 项 4 组可折叠设置页与 20 项行级全文搜索；支持「安全请求限制」与「Komiic 当日配额校准」独立控制；API Key 与自建书库凭据均经 **Windows DPAPI** 加密保存。

---

## 下载与运行

当前最新版本为 **[v1.4.1](https://github.com/kysl2333/gamanga/releases/tag/v1.4.1)**，适用于 **Windows 10 / 11 (x64)**。两种绿色免安装 ZIP 均自带精简 Java 运行时，解压后运行 `Gamanga\Gamanga.exe` 即可使用。

| 发行包 | 内置组件与插件 | 适用场景 |
| --- | --- | --- |
| **全量版（推荐）**<br>`Gamanga-1.4.1-windows-x64-full.zip` | **内置浏览器内核（JCEF）+ AI 推理底座（DirectML GPU/CPU）+ GPU OCR 基础三件套（气泡检测 GPU 推荐版 + PP-OCRv6）+ 双超分模型（SPAN 2× & Real-CUGAN v3 2×）** | **开箱即用**，首次安装即开启本地 OCR 与超分总开关，免去基础模型下载；智能擦除（LaMa FP16 GPU）按需在设置页一键下载 |
| **轻量版**<br>`Gamanga-1.4.1-windows-x64-slim.zip` | **不含任何插件**（浏览器内核、本地 OCR、超分均按需下载） | 体积最小、纯本地/在线阅读，或直接复用本机已有的插件目录 |

### 安装与升级提示
- **中文路径兼容**：若解压路径含非 ASCII 字符，全量版会在首次启动时自动将内置浏览器内核与 AI 插件补齐/迁移至纯 ASCII 目录（默认 `%LOCALAPPDATA%\Gamanga\plugins`，可在设置中自定义）。
- **平滑覆盖升级**：升级前请先彻底退出程序（包括系统托盘图标），覆盖新版的 `app\` 与 `runtime\` 目录即可保留全部书架、进度与设置。

---

## 使用注意

- **在线图源限流**：程序已内置安全请求节流与保护机制；高频批量刷新或大批量下载仍可能触发源站限流，遇到提示时请适当放缓操作。
- **代理与网络**：部分站点或推荐源在直连环境下可能较慢或不可达，可在「设置 → 源站与网络」配置全局 HTTP/SOCKS5 代理或按源独立代理策略。
- **网页登录与配额**：需要登录验证的源可在内置浏览器完成登录，登录态仅留存本机；Komiic 每日配额可在设置页查看校准并自定义预警阈值。

---

## 数据位置与备份

- **用户数据目录**：`%LOCALAPPDATA%\Gamanga\` 存放 SQLite 书库、图源配置、封面缓存、日志与默认下载目录（下载、书库与截图目录均支持自定义）。
- **凭据加密**：AI API Key、Bangumi 令牌与自建书库密码均经 **Windows DPAPI** 加密存储。
- **同步与迁移**：支持 WebDAV 双向合并同步、本地备份导出与 Mihon `.tachibk` 备份导入。

---

## 技术栈与从源码构建

| 层次 | 主要组件 |
| --- | --- |
| **界面与桌面框架** | Kotlin · Compose Multiplatform (Desktop) · Skiko / Skia · JNA |
| **本地 AI 推理引擎** | Rust (`cdylib`) · ONNX Runtime · DirectML GPU / CPU |
| **数据与存储** | SQLDelight · SQLite (WAL) · kotlinx.serialization · WebDAV · PDFBox / junrar / Commons Compress |
| **内嵌浏览器** | JCEF (Chromium Embedded Framework) |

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

- 完整许可与第三方组件归属：[LICENSE](LICENSE) · [NOTICE](NOTICE)
- 版本变更详情：[CHANGELOG.md](CHANGELOG.md)
