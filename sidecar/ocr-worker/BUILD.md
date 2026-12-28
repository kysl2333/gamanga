# Gamanga Local AI Core (`gamanga_ai_core.dll` / `gamanga-ocr-worker`)

轻量级 Rust ONNX Runtime（DirectML / WebGPU / NV TensorRT RTX GPU + CPU）推理引擎，提供**独立子进程 `gamanga-ocr-worker.exe`** 与**进程内动态库 `gamanga_ai_core.dll`**（JDK 25 Panama FFM `java.lang.foreign`）双形态。Windows 下只要同时存在 `gamanga-ocr-worker.exe` 与 `onnxruntime.dll`，默认优先使用独立子进程运行 AI 推理，将 DirectML 的进程级单例 `ID3D12Device` 与主进程 Skiko D3D12 UI 渲染设备物理隔离，从根源避免核显驱动超时或设备移除拖垮主程序；亦支持通过 `-Dgamanga.ai.inProcess=true` 切回进程内 DLL（或在仅部署 DLL 时自动回退），`gamanga-ocr-worker.exe` 同时提供 `--inspect` 模型检查能力。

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

编译产物 `sidecar/target/release/gamanga-ocr-worker.exe`（Windows 默认独立隔离进程与 `--inspect` 工具）、`sidecar/target/release/gamanga_ai_core.dll`（进程内 DLL 回退 / `-Dgamanga.ai.inProcess=true`）与上述 `onnxruntime.dll` / `DirectML.dll` / `onnxruntime_providers_shared.dll` 复制到 Gamanga 统一插件目录：

```text
<PluginRoot>\translate\bin\gamanga-ocr-worker.exe
<PluginRoot>\translate\bin\gamanga_ai_core.dll
<PluginRoot>\translate\bin\onnxruntime.dll
<PluginRoot>\translate\bin\DirectML.dll
<PluginRoot>\translate\bin\onnxruntime_providers_shared.dll
```

完成后在 Gamanga「设置 → 扩展 → AI 与扩展 → 本地 OCR 与智能擦除」点击「刷新」即可识别就绪。

## 杀毒软件兼容与防闪退加固机制

1. **默认独立进程 GPU 隔离 + 进程内 DLL 兼容回退**：Windows 下 `D3D12CreateDevice` 对同一物理适配器返回进程级单例 `ID3D12Device`，若 DirectML 与 Skiko D3D12 同处 `javaw.exe`，核显驱动重置/设备移除会同步令 UI 的 `ID3D12Device` 失效并引发 `skiko-windows-x64.dll` 崩溃。应用默认通过长驻 `gamanga-ocr-worker.exe`（与 DLL 共用 `handle_json_command_locked` 全功能管线，含超分/OCR/LaMa/分镜/FP16/异步计算队列）物理隔离 AI 与 UI 的 D3D12 设备；如在特定环境下需规避杀毒软件子进程拦截，可通过 `-Dgamanga.ai.inProcess=true` 切回 Panama FFM 进程内 `gamanga_ai_core.dll`。
2. **DLL 搜索路径与多 GPU 执行提供程序探测**：加载前调用 Win32 `SetDllDirectoryW` 并预加载同目录 `DirectML.dll` / `onnxruntime_providers_shared.dll` / 可选 `onnxruntime_providers_nv_tensorrt_rtx.dll`，避免命中 `System32` 旧版 DLL；默认按 `DirectML → WebGPU → CPU` 顺序探测（显式启用 `.error_on_failure()` 防止 ORT 静默回退 CPU 误报 GPU），支持通过环境变量 `GAMANGA_ORT_GPU_EP`（`directml` / `webgpu` / `nvrtx` / `auto`）自定义优先序。
3. **FFI Panic 隔离与 GPU 闪退熔断哨兵**：Rust 所有 `extern "C"` 导出入口均由 `std::panic::catch_unwind` 包裹并带 Mutex 中毒自愈，绝不跨 FFI 拖垮 JVM；首次 GPU 推理前写入 `plugins/translate/gpu_inflight.flag` 并在返回后立即清除，若遇异常显卡驱动导致硬崩溃，下次启动自动切入 CPU 兼容模式（`gpu_safe_mode.flag`）避免陷入打开即闪退的死循环。
4. **ABI v4 零磁盘内存缓冲、可取消超分与 DirectML 独立异步计算队列**：`gamanga_ai_abi_version()` 当前为 `4`，在保留 ABI v1 `gamanga_ai_call` 文件协议、ABI v2 `gamanga_ai_upscale_mem` / `gamanga_ai_analyze_mem` / `gamanga_ai_free_buf` / `gamanga_ai_debug_live_buf_allocs` 与 ABI v3 `gamanga_ai_detect_panels_mem`（可选 RF-DETR `panel_detector.onnx` 双输出 + 泛洪轮廓/XY-Cut 回退）向后兼容的基础上，新增协作取消入口 `gamanga_ai_cancel_upscale` 与 `dml_compute.rs`（纯 Win64 COM FFI 经 `OrtDmlApi::SessionOptionsAppendExecutionProvider_DML1` 将 DirectML 会话挂载到独立硬件 `D3D12_COMMAND_LIST_TYPE_COMPUTE` 异步计算队列，隔离 Windows DWM/Skiko/RDP 3D 渲染管线并防核显驱动 TDR，失败时自动无损回退默认 DirectML EP）。
