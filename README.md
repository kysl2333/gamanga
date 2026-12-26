<div align="center">

<img src="docs/images/logo.png" width="104" height="104" alt="Gaaa漫画 · Gamanga Logo" />

# Gaaa漫画 · Gamanga

**面向 Windows 的现代化桌面漫画阅读器 · Rust 三核驱动 · JDK 25 零 JNA · 开放插件生态 + 本地 GPU AI**

<p>
  <a href="https://github.com/kysl2333/gamanga/actions"><img src="https://img.shields.io/github/actions/workflow/status/kysl2333/gamanga/ci.yml?branch=main&label=CI&style=for-the-badge" alt="CI Status" /></a>
  <img src="https://img.shields.io/badge/Windows-10%20%2F%2011%20x64-0078D6?style=for-the-badge&logo=windows" alt="Windows x64" />
  <a href="#从源码构建"><img src="https://img.shields.io/badge/Kotlin%20%2B%20Compose%20%2B%20Rust-JDK%2025-7F52FF?style=for-the-badge&logo=kotlin" alt="Tech Stack" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-34C759?style=for-the-badge" alt="License" /></a>
</p>

[核心特性](#核心特性) · [架构概览](#架构概览) · [更新日志](CHANGELOG.md) · [从源码构建](#从源码构建) · [许可与声明](#许可与署名)

</div>

> **合规定位与免责声明**：Gamanga 是一款开源本地漫画阅读器与通用扩展运行时，**不内置、不提供、不托管、不分发任何第三方漫画内容或在线漫画站源**。所有本地内容由用户自行导入管理；自建书库与扩展插件均由用户自行配置或安装，其内容版权归各权利人所有。

> **说明**：当前为全面转向开放插件化架构后的公开源码仓库（开发占位版本 `0.1.0-dev`）。完整产品介绍、合规截图预览与首个正式发行包正在筹备中。

---

## 核心特性

- **开放 JS 插件生态与纯本地双模式**：内建基于 QuickJS-NG 的隔离插件运行时与 Bento 风格发现页，兼容 Venera 扩展协议并支持多仓库订阅、隔离账号与 DPAPI Cookie 持久化；一键切换「纯本地看书模式」即可彻底隔离在线功能，轻量专注本地阅读。
- **全栈本地 8 格式与自建书库**：支持文件夹、`.cbz` / `.zip` / `.cbr` / `.rar`（含 RAR5）/ `.cb7` / `.7z` / `.pdf` / `.epub` / `.jxl` / `.avif`（含 2 层嵌套归档）、SMB 共享、**WebDAV 三态挂载与 HTTP Range 免整包直读**、**本地多单行本无损聚合**，并接入 **Komga / Kavita / OPDS**。
- **本地 GPU AI 视觉与翻译管线**：支持免 Key 与多模型 API 翻译、自动竖排/横排气泡排版、阅读器内术语词表（Glossary）、PP-OCRv6 + LaMa 精准文字行擦除、**2 档 2× 超分辨率**（ArtCNN / Real-CUGAN，含 AMD/Intel 核显防 TDR 保护）与 **AI 分镜导览（RF-DETR）**。
- **沉浸式多开阅读器**：条漫 / 单页 / 双页无隙拼接、单页偏移与中缝连续滑块、光标锚点丝滑缩放、四向旋转、手动切白边、SkSL GPU 抗摩尔纹、右键手势定制、超 150 话目录分段与系统 `.cbz/.cbr/.cb7` 文件关联直开。
- **书库组织、统计与桌面体验**：收藏 / 分类 / 多维标签 / 动态智能合集四层组织、多音字拼音混排搜索、双模式 5 套主题（含标准深色）、阅读统计中心（防挂机计时 + 热力日历）、可定制底部 Dock、WebDAV 双向合并同步（Schema v19）与 Mihon `.tachibk` 兼容导入。

---

## 架构概览

采用 **Kotlin + Compose Multiplatform (Desktop) + Eclipse Temurin JDK 25 LTS（Panama FFM 零 JNA）+ Rust 三核原生引擎**：

| 原生核心 | ABI | 主要职责 |
| --- | --- | --- |
| `gamanga_ai_core.dll` | v4 | ONNX Runtime（DirectML / WebGPU / NV TensorRT RTX / CPU）、DXGI 显存探测、气泡检测、OCR、LaMa 修复、超分与分镜检测 |
| `gamanga_archive_core.dll` | v6 | PDFium 原生渲染、ZIP/CBZ/EPUB/7z 流式归档与打包、WebDAV Range 直读与流式 XML、Win32 `FindFirstFileExW` + `blake3` 扫描、AVIF/JXL 解码 |
| `gamanga_plugin_core.dll` | v2 | QuickJS-NG 沙箱运行时、`wreq` 原生网络核、Range 206 下载、HTML 解析、加解密与原生像素解扰 |

---

## 界面预览

> 新版合规展示截图筹备中（旧版截图已移除），将在首个正式发行版本发布前补充。

---

## 从源码构建

前置依赖：**JDK 25**（编译与测试工具链）、**Rust 工具链**（固定版本见 `sidecar/rust-toolchain.toml`）及 Windows MSVC BoringSSL 构建依赖（CMake / Ninja / NASM / LLVM / Perl）：

```powershell
# 1. 构建并测试 Rust 三核
cd sidecar
cargo clippy --locked --workspace --all-targets -- -D warnings
cargo test --locked --workspace
cargo build --locked --workspace --release --lib --bin gamanga-ocr-worker
cd ..

# 2. 编译与测试 Kotlin 桌面端
.\gradlew.bat :app:compileKotlinDesktop -Pgamanga.werror=1
.\gradlew.bat :app:desktopTest -Dgamanga.excludeWebView=1
.\gradlew.bat :app:createDistributable
```

> 若工程位于含非 ASCII 字符的路径，可追加 `-Pgamanga.buildDir=D:/gamanga-build` 指定纯 ASCII 构建目录。

---

## 许可与署名

采用 **Apache License 2.0** 开源许可（详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)）；许可证不授予 `Gamanga` / `Gaaa漫画` 名称与图标商标使用权。完整里程碑与实测性能对比见 [CHANGELOG.md](CHANGELOG.md)。
