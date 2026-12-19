<div align="center">

<img src="docs/images/logo.png" width="104" height="104" alt="Gaaa漫画 · Gamanga Logo" />

# Gaaa漫画 · Gamanga

**面向 Windows 的现代化桌面漫画阅读器 · Rust 双核驱动 · JDK 25 零 JNA · 全链路 GPU 加速**

<p>
  <a href="https://github.com/kysl2333/gamanga/releases/tag/v1.5.0"><img src="https://img.shields.io/github/v/release/kysl2333/gamanga?label=Release&color=0A84FF&style=for-the-badge" alt="Release" /></a>
  <a href="https://github.com/kysl2333/gamanga/releases/tag/v1.5.0"><img src="https://img.shields.io/badge/Windows-10%20%2F%2011%20x64-0078D6?style=for-the-badge&logo=windows" alt="Windows x64" /></a>
  <a href="#从源码构建"><img src="https://img.shields.io/badge/Kotlin%20%2B%20Compose%20%2B%20Rust-JDK%2025-7F52FF?style=for-the-badge&logo=kotlin" alt="Tech Stack" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-34C759?style=for-the-badge" alt="License" /></a>
</p>

[立即下载 v1.5.0](https://github.com/kysl2333/gamanga/releases/tag/v1.5.0) · [效果预览](#界面与效果预览) · [核心功能](#核心功能) · [发行包对比](#下载与运行) · [更新日志](CHANGELOG.md) · [从源码构建](#从源码构建)

</div>

> **免责声明**：本程序不提供、托管或分发任何漫画内容。在线内容均由第三方站点提供，版权归各权利人所有；本地内容由用户自行导入管理。

---

## 核心功能

- **AI 漫画翻译（免费 + 多模型 API + 专业竖排排版）**：支持免 Key 的 **B 站免费翻译** 与 **OpenAI / Gemini / DeepSeek / MiMo / 通义千问 / 硅基流动 / 自定义 API**；提供整页/双页当前页优先同译、自动竖排/横排排版（竖排标点/避头点/纵中横）、思考强度切换、框选翻译、持续翻译、提前预译下一屏与左键按住透视原文。
- **Rust 双核引擎 + JDK 25 Panama FFM（零 JNA）**：进程内 `gamanga_ai_core.dll`（ABI v3 零磁盘直传、AI 分格导览检测、DirectML / WebGPU / NV TensorRT RTX GPU 探测与安全熔断）与 `gamanga_archive_core.dll`（ABI v4 原生 PDFium、ZIP/CBZ/EPUB/7z 流式归档与 CBZ 打包、纯 Rust JPEG XL 解码、Win32 原生 SMB/DPAPI），彻底告别外部子进程与 JNA 开销。
- **2× 双模型漫画超分辨率**：内置 **轻量（SPAN 2×）** 与 **高精度（Real-CUGAN v3 2×）**，支持 GPU 512 大切块流水线并行与零解码直出；原图零等待展示、后台渐进式 2× 无缝替换，跨本记忆档位并支持高分辨率原图自动预降采样直开超分。
- **沉浸式多开阅读器**：支持条漫 / 单页 / 双页无隙拼接、**AI 分格导览（Guided View）**逐格平滑聚焦、四向旋转（`R`）、手动四向切白边、纸质纤维护眼滤镜、右键 2.2× 放大镜、恒速自动滚动、页内书签与一键无损截图。
- **本地 8 格式、纯本地模式 & 自建书库**：支持一键切换「纯本地看书模式」（彻底隔离在线项、零预热轻量启动）；独立「书库浏览器」流式直读文件夹 / `.cbz` / `.zip` / `.cbr` / `.rar`（含 RAR5）/ `.cb7` / `.7z` / `.pdf` / `.epub`（支持 2 层嵌套归档与目录穿透）与 SMB 共享，支持 **WebDAV 独立书库挂载**（三态目录池勾选与按需同步）、**本地多单行本聚合为单部合订本**，并接入 **Komga / Kavita / OPDS** 远端书库与统一离线下载，支持无损导出 `.cbz`。
- **书架与桌面体验**：堆叠动效多维分类、更新流时间线、多源并行搜索、Bangumi 推荐联动、WebDAV 双向合并同步、Mihon `.tachibk` 备份导入、常驻系统托盘与 Windows DPAPI 凭据加密。

---

## 界面与效果预览

### 1. 书架、发现与独立书库浏览器

| 书架与堆叠分类 | 发现与 Bangumi 推荐 |
| :---: | :---: |
| ![书架与分类](docs/images/shelf.png) | ![发现与推荐](docs/images/discover.jpg) |

<div align="center">
  <img src="docs/images/library-browser.jpg" width="92%" alt="书库浏览器（本地 8 格式与 Komga/Kavita/OPDS）" />
  <br />
  <sub><b>独立「书库浏览器」窗口</b>：本地 8 格式与 Komga / Kavita / OPDS 一键切换，支持拖拽导入与增量扫描</sub>
</div>

### 2. 2× AI 漫画超分辨率（Real-CUGAN v3 对比）

| 超分前（原图） | 开启高精度超分后（Real-CUGAN v3 2× · DirectML GPU） |
| :---: | :---: |
| ![超分前](docs/images/upscale-before.jpg) | ![高精度超分后](docs/images/upscale-after.jpg) |

### 3. 高精度超分 + 实时 AI 漫画翻译 + 智能擦除

<div align="center">
  <img src="docs/images/ai-translate-upscale.jpg" width="96%" alt="双页高精度超分与实时 AI 漫画翻译效果" />
  <br />
  <sub><b>双页同步 AI 翻译 + 高精度超分</b>：纯白气泡轮廓贴合不遮图 + LaMa 精准文字行擦除 + 原位自动排版</sub>
</div>

---

## 下载与运行

最新版本 **[v1.5.0](https://github.com/kysl2333/gamanga/releases/tag/v1.5.0)**（Windows 10 / 11 x64），绿色免安装、内置精简 JDK 25 运行时，解压后运行 `Gamanga\Gamanga.exe` 即可。

| 发行包 | 内置组件 | 适用场景 |
| --- | --- | --- |
| **全量版（推荐）**<br>`Gamanga-1.5.0-windows-x64-full.zip` | **浏览器内核（JCEF）+ Rust 双核（AI 推理底座 + 归档/PDF/Win32 引擎）+ GPU OCR 基础三件套 + 双超分模型（SPAN 2× & Real-CUGAN 2×）** | **开箱即用**；智能背景擦除（LaMa FP16 GPU）按需在设置页一键下载 |
| **轻量版**<br>`Gamanga-1.5.0-windows-x64-slim.zip` | **不含插件**（浏览器内核、OCR、超分均按需下载） | 体积最小，纯阅读或复用本机已有插件目录 |

- **中文路径兼容**：解压路径含非 ASCII 字符时，全量版首次启动自动将内置插件迁移至纯 ASCII 目录（默认 `%LOCALAPPDATA%\Gamanga\plugins`）。
- **覆盖升级**：彻底退出旧版（含系统托盘）后覆盖 `app\` 与 `runtime\` 目录即可保留全部书架、进度与设置。
- **数据与备份**：用户数据位于 `%LOCALAPPDATA%\Gamanga\`；API Key、令牌与自建书库密码均经 **Windows DPAPI** 加密保存，支持 WebDAV 双向合并与 Mihon 备份导入。

---

## 从源码构建

技术栈：**Kotlin · Compose Multiplatform (Desktop) · Rust 双核 (`cdylib`) + ONNX Runtime · JDK 25 Panama FFM · SQLDelight · JCEF**。需 **JDK 25**：

```powershell
.\gradlew.bat :app:compileKotlinDesktop   # 编译桌面端
.\gradlew.bat :app:desktopTest            # 运行单元测试
.\gradlew.bat :app:createDistributable    # 生成 Windows 本地分发包
```

> 若工程位于含非 ASCII 字符的路径，可加 `-Pgamanga.buildDir=D:/gamanga-build` 指定纯 ASCII 构建目录。

---

## 许可与署名

采用 **Apache License 2.0** 开源许可（详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)）；许可证不授予 `Gamanga` / `Gaaa漫画` 名称与图标商标使用权。完整变更见 [CHANGELOG.md](CHANGELOG.md)。
