# Gamanga Local AI Core (`gamanga_ai_core.dll` / `gamanga-ocr-worker`)

轻量级 Rust ONNX Runtime（DirectML / WebGPU / NV TensorRT RTX GPU + CPU）推理引擎，默认以**进程内动态库 `gamanga_ai_core.dll`** 形式通过 JDK 25 Panama FFM（`java.lang.foreign`）加载运行于 `javaw.exe` 内部（零子进程拉起，规避杀毒软件子进程行为拦截），同时保留独立 CLI `gamanga-ocr-worker.exe` 作为兼容回退与 `--inspect` 模型检查工具。

## 前置依赖（Windows x64）

1. **Visual Studio Build Tools（MSVC C++ 工具链）**。
2. **Rust 工具链（固定版本见 `sidecar/rust-toolchain.toml`，当前为 `1.100.1` + `x86_64-pc-windows-msvc`）**：如未安装 `cargo`，运行以下命令一键安装：
   ```powershell
   winget install --id Rustlang.Rustup -e
   ```
   安装完成后重开终端验证：`cargo --version`（在 `sidecar/` 目录中 `rustup` 会自动读取 `rust-toolchain.toml`）。

## 运行库 DLL 获取

GitHub 上 ONNX Runtime 的发行包自 1.25 起不再提供 DirectML 版本，最后一个带 DirectML EP 的官方构建是 `onnxruntime-directml` 1.24.4（内含 DirectML 1.15.4）。`ort` 按基础 API 17 编译，可直接加载 1.24.x，无需额外安装 Python 包，从 PyPI wheel 里提取即可：

```powershell
$tmp = "$env:TEMP\ort-dml"
New-Item -ItemType Directory -Force $tmp | Out-Null
python -m pip download onnxruntime-directml==1.24.4 --no-deps --only-binary=:all: -d $tmp
Copy-Item "$tmp\*.whl" "$tmp\ort.zip"
Expand-Archive "$tmp\ort.zip" "$tmp\extracted" -Force
# 所需 DLL 位于 $tmp\extracted\onnxruntime\capi\
```

## 编译与部署到插件目录

在 `sidecar/` 工作区根目录使用 `--locked` 严格按已审 `Cargo.lock` 构建全部发布产物（`gamanga_ai_core.dll`、`gamanga_archive_core.dll` 与回退可执行文件 `gamanga-ocr-worker.exe`）：

```powershell
cd sidecar
cargo build --locked --workspace --release --lib --bin gamanga-ocr-worker
```

编译产物 `sidecar/target/release/gamanga_ai_core.dll`（进程内首选）、`sidecar/target/release/gamanga-ocr-worker.exe`（完整版随包附带的兼容回退与 `--inspect` 工具）与上述 `onnxruntime.dll` / `DirectML.dll` / `onnxruntime_providers_shared.dll` 复制到 Gamanga 统一插件目录：

```text
<PluginRoot>\translate\bin\gamanga_ai_core.dll
<PluginRoot>\translate\bin\onnxruntime.dll
<PluginRoot>\translate\bin\DirectML.dll
<PluginRoot>\translate\bin\onnxruntime_providers_shared.dll
# 可选兼容回退：
<PluginRoot>\translate\bin\gamanga-ocr-worker.exe
```

完成后在 Gamanga「设置 → 插件 → 本地 OCR 与智能擦除」点击「刷新」即可识别就绪。

## 杀毒软件兼容与防闪退加固机制

1. **进程内 DLL 零子进程架构（已默认启用）**：应用优先通过 Panama FFM 加载 `gamanga_ai_core.dll`，不再派生外部 `.exe` 子进程或使用 stdin/stdout 管道，从根源消除 360 安全卫士等 HIPS 的「Java Webshell / 异常子进程」启发式误报。
2. **DLL 搜索路径与多 GPU 执行提供程序探测**：加载前调用 Win32 `SetDllDirectoryW` 并预加载同目录 `DirectML.dll` / `onnxruntime_providers_shared.dll` / 可选 `onnxruntime_providers_nv_tensorrt_rtx.dll`，避免命中 `System32` 旧版 DLL；默认按 `DirectML → WebGPU → CPU` 顺序探测（显式启用 `.error_on_failure()` 防止 ORT 静默回退 CPU 误报 GPU），支持通过环境变量 `GAMANGA_ORT_GPU_EP`（`directml` / `webgpu` / `nvrtx` / `auto`）自定义优先序。
3. **FFI Panic 隔离与 GPU 闪退熔断哨兵**：Rust 所有 `extern "C"` 导出入口均由 `std::panic::catch_unwind` 包裹并带 Mutex 中毒自愈，绝不跨 FFI 拖垮 JVM；首次 GPU 推理前写入 `plugins/translate/gpu_inflight.flag` 并在返回后立即清除，若遇异常显卡驱动导致硬崩溃，下次启动自动切入 CPU 兼容模式（`gpu_safe_mode.flag`）避免陷入打开即闪退的死循环。
4. **ABI v3 零磁盘内存缓冲与分格导览通道**：`gamanga_ai_abi_version()` 当前为 `3`，在保留 ABI v1 `gamanga_ai_call` 文件协议与 ABI v2 `gamanga_ai_upscale_mem` / `gamanga_ai_analyze_mem` / `gamanga_ai_free_buf` / `gamanga_ai_debug_live_buf_allocs` 向后兼容的基础上，新增 `gamanga_ai_detect_panels_mem`，支持编码原图内存直传分格检测：优先加载可选模型 `<PluginRoot>\translate\models\panel\panel_detector.onnx`（原生支持 RF-DETR `dets`/`labels` 双输出并基于文字框纵横比推断 `suggested_rtl`，同时兼容标准 YOLO 单张量输出），未安装模型或检测为空时自动回退内置泛洪轮廓 + X-Y 缝隙切分算法，并按 RTL / LTR 翻页方向完成递归 XY-Cut 与拓扑阅读序排序。
