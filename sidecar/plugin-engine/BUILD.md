# `gamanga-plugin-engine` (`gamanga_plugin_core.dll`) 构建说明

本 crate 隶属 `sidecar/` Cargo Workspace，产出 Windows x64 进程内动态库 `gamanga_plugin_core.dll`（当前 C-ABI 版本：`v1`），为 Gamanga V2 提供沙箱化的 QuickJS-NG（`rquickjs`）脚本运行时、原生 `scraper` HTML/CSS 选择器、RustCrypto 常见加解密/哈希/Gzip 原语、无阻塞 Host-Effect 步进调度与原生 RGBA 像素块重排能力。

## 1. 本地编译

在 `sidecar/` 目录执行：

```powershell
cd sidecar
cargo clippy --locked -p gamanga-plugin-engine --all-targets -- -D warnings
cargo test --locked -p gamanga-plugin-engine
cargo build --locked -p gamanga-plugin-engine --release --lib
```

编译产物位于：`sidecar/target/release/gamanga_plugin_core.dll`。

## 2. 导出 C-ABI（v1）

- `gamanga_plugin_abi_version() -> u32`（返回 `1`）
- `gamanga_plugin_debug_live_buf_allocs() -> u64` / `gamanga_plugin_debug_live_str_allocs() -> u64`
- `gamanga_plugin_create(config_json) -> *mut c_char`（创建隔离实例，默认 64 MiB 内存上限）
- `gamanga_plugin_load_script(instance_id, script_utf8, filename_utf8) -> *mut c_char`（装载脚本并提取 `ComicSource` 清单）
- `gamanga_plugin_call_start(instance_id, method, args_json, timeout_ms) -> *mut c_char`（发起调用并步进至完成或首个待执行 Host Effect）
- `gamanga_plugin_call_resume(instance_id, call_id, effect_id, ok, payload_json, timeout_ms) -> *mut c_char`（回填宿主异步结果并继续步进）
- `gamanga_plugin_cancel(instance_id) -> i32`（立即触发 QuickJS 字节码中断）
- `gamanga_plugin_destroy(instance_id) -> i32`（销毁实例并回收工作线程与运行时内存）
- `gamanga_plugin_rearrange_rgba(in_ptr, in_len, width, height, ops_json, out_ptr, out_len, out_cap) -> *mut c_char`（原生 RGBA8888 像素块重排）
- `gamanga_plugin_free_str(ptr)` / `gamanga_plugin_free_buf(ptr, len, cap)`
