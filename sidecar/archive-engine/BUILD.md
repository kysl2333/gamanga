# `gamanga-archive-engine` (`gamanga_archive_core.dll`) 构建说明

本 crate 隶属 `sidecar/` Cargo Workspace，产出 Windows x64 进程内动态库 `gamanga_archive_core.dll`（当前 C-ABI 版本：`v4`，100% 向下兼容 `v1`/`v2`/`v3`），为 Gamanga 提供原生 PDFium 渲染、ZIP/CBZ/EPUB/7z 流式归档解析与打包、纯 Rust JPEG XL（`jxl-oxide`）解码与 Win32 原生 SMB/DPAPI 互操作能力。

## 1. 本地编译

在 `sidecar/` 目录执行：

```powershell
cd sidecar
cargo build -p gamanga-archive-engine --release --lib
```

编译产物位于：`sidecar/target/release/gamanga_archive_core.dll`。

## 2. 运行期部署与回退

- 将 `gamanga_archive_core.dll` 与官方/社区编译的 Windows x64 `pdfium.dll` 放置于插件目录 `<PluginRoot>\archive\bin\`（或 `<PluginRoot>\translate\bin\`）。
- 若上述任一 DLL 缺失或初始化失败，Kotlin 侧 `NativeArchiveBridge` 会自动回退至既有 Apache PDFBox 3.x 后端，不影响正常阅读。

## 3. 导出 C-ABI（v4，向下兼容 v1/v2/v3）

- `gamanga_archive_abi_version() -> u32`（返回 `4`）
- `gamanga_archive_debug_live_buf_allocs() -> u64`（当前未释放原生缓冲计数）
- `gamanga_archive_init_pdfium(pdfium_dll_path) -> i32`
- `gamanga_archive_pdfium_ready() -> i32`
- `gamanga_archive_pdf_inspect(pdf_path) -> *mut c_char`（JSON，需调用 `gamanga_archive_free_str`）
- `gamanga_archive_pdf_render_rgba(pdf_path, page_index, max_side_px, out_ptr, out_len, out_cap) -> *mut c_char`（返回 JSON + RGBA8888 连续缓冲，需分别调用 `gamanga_archive_free_buf` 与 `gamanga_archive_free_str`）
- `gamanga_archive_pdf_evict(pdf_path) -> i32` / `gamanga_archive_pdf_clear_all() -> i32`（同步驱逐 PDF 句柄）
- `gamanga_archive_zip_list(archive_path) -> *mut c_char`（ZIP/CBZ/EPUB 条目列表，直接读取 Central Directory 零 LFH 寻道，支持 UTF-8 + CP437/GBK 回退与两级锁 3 条目 LRU 句柄池）
- `gamanga_archive_zip_read(archive_path, entry_name, out_ptr, out_len, out_cap) -> *mut c_char`（按索引解压条目，内置 128 MiB 防爆上限）
- `gamanga_archive_zip_read_optional(archive_path, exact_or_suffix, out_ptr, out_len, out_cap) -> *mut c_char`（三级优先级可选元数据读取）
- `gamanga_archive_sevenz_list(archive_path) -> *mut c_char`（7z/CB7 目录列表，自动过滤目录与 `is_anti_item`）
- `gamanga_archive_sevenz_read(archive_path, entry_name, out_ptr, out_len, out_cap) -> *mut c_char`（基于 `sevenz-rust2` `for_each_entries_with_decision` + `EntryDecision::Stop` 早停、`extract_lock`/缓存状态锁分离与 48 MiB 预算 / 6 页固实前瞻 LRU / 代际抢占的 7z 条目读取，支持 LZMA2/BZip2/Zstd）
- `gamanga_archive_sevenz_read_optional(archive_path, exact_or_suffix, out_ptr, out_len, out_cap) -> *mut c_char`（带中央目录预检与三级优先级的可选元数据读取，缺失条目毫秒级返回）
- `gamanga_archive_evict(archive_path) -> i32` / `gamanga_archive_clear_all() -> i32`（同步驱逐 ZIP/PDF 句柄、清理 7z 固实前瞻缓存并递增代际计数以释放 Windows 文件锁）
- `gamanga_archive_smb_list_shares(host) -> *mut c_char`（v3：Win32 `NetShareEnum` 枚举磁盘共享，零 `net.exe` 子进程且与 OS 语言无关）
- `gamanga_archive_smb_connect(remote_unc, username, password) -> *mut c_char`（v3：Win32 `WNetAddConnection2W` 非持久化认证，支持 `IPC$` 与磁盘共享，调用后立即易失清零凭据缓冲）
- `gamanga_archive_smb_list_mapped() -> *mut c_char`（v3：Win32 `WNetOpenEnumW` / `WNetEnumResourceW` 枚举已连接与已记忆网络驱动器）
- `gamanga_archive_dpapi_protect(in_ptr, in_len, out_ptr, out_len, out_cap) -> *mut c_char` / `gamanga_archive_dpapi_unprotect(...)`（v3：Win32 `CryptProtectData` / `CryptUnprotectData`，启用 `CRYPTPROTECT_UI_FORBIDDEN`，16 MiB 上限，与 JNA `Crypt32Util` 字节级双向互通）
- `gamanga_archive_zip_pack(spec_json) -> *mut c_char`（v4：流式原生 CBZ 打包，支持图片 `Stored` 零二次压缩 + `ComicInfo.xml` `Deflated` + 临时文件原子落盘与路径穿越防护）
- `gamanga_archive_image_decode_rgba(in_ptr, in_len, out_ptr, out_len, out_cap) -> *mut c_char`（v4：纯 Rust `jxl-oxide` JPEG XL 解码为紧致 RGBA8888 像素，支持灰度/RGB/RGBA/CMYK、16 额外通道上限、自定义 ICC 安全跳过与 `AllocTracker` 512 MiB / 16384px / 256 MiB 防爆上限）
- `gamanga_archive_free_str(ptr)` / `gamanga_archive_free_buf(ptr, len, cap)`
