# `gamanga-archive-engine` (`gamanga_archive_core.dll`) 构建说明

本 crate 隶属 `sidecar/` Cargo Workspace，产出 Windows x64 进程内动态库 `gamanga_archive_core.dll`（当前 C-ABI 版本：`v6`，100% 向下兼容 `v1`–`v5`），为 Gamanga 提供原生 PDFium 渲染、ZIP/CBZ/EPUB/7z 流式归档解析与打包、纯 Rust JPEG XL/AVIF 解码、流式条漫分片/封面缩解/单步反混淆图像管线、WebDAV 流式 `PROPFIND` 与远端 Range ZIP/PDF 直读、Win32 `FindFirstFileExW` + `blake3` 批量目录扫描与 SMB/DPAPI 互操作能力。

## 1. 本地编译

本工作区通过 `sidecar/rust-toolchain.toml` 固定已验证的 Rust 工具链（`1.100.1` + MSVC），构建与测试均需附带 `--locked` 以严格锁定 `sidecar/Cargo.lock`。

在 `sidecar/` 目录执行：

```powershell
cd sidecar
# 仅构建归档引擎动态库：
cargo build --locked -p gamanga-archive-engine --release --lib
# 或一次性构建完整版发行所需的全部 Rust 产物（两 DLL + 回退 CLI EXE）：
cargo build --locked --workspace --release --lib --bin gamanga-ocr-worker
```

编译产物位于：`sidecar/target/release/gamanga_archive_core.dll`。

## 2. 运行期部署、PDFium 按需契约与回退

- **完整版随包范围**：完整版发行包默认随包部署 `gamanga_archive_core.dll`（提供 ZIP/CBZ/EPUB/7z 流式归档、JXL 解码与 Win32 SMB/DPAPI 原生加速），**不随包附带 `pdfium.dll`**。
- **`pdfium.dll` 按需部署**：如需启用原生 PDFium 渲染，请自行获取 Windows x64 `pdfium.dll` 并放置于 `<PluginRoot>\archive\bin\`（与 `gamanga_archive_core.dll` 同目录，或回退目录 `<PluginRoot>\translate\bin\`）。
- **后端状态与重启生效条件**：不能仅凭 `gamanga_archive_core.dll` 存在推断 PDF 使用原生 PDFium；当 `pdfium.dll` 未部署或初始化失败时，`NativeArchiveBridge` 会记录后端状态并自动回退至 Apache PDFBox 3.x。**进程内仅在首次加载原生归档引擎时探测一次 `pdfium.dll`，运行期不会热重载或重复探测**，因此在应用运行期间补放或替换 `pdfium.dll` 后需**重启应用**生效。

## 3. 导出 C-ABI（v6，向下兼容 v1–v5）

- `gamanga_archive_abi_version() -> u32`（返回 `6`）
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
- `gamanga_archive_image_decode_rgba(in_ptr, in_len, out_ptr, out_len, out_cap) -> *mut c_char`（v4：纯 Rust `jxl-oxide` / `rav1d` JPEG XL 与 AVIF 解码为紧致 RGBA8888 像素，内置像素预算与防爆上限）
- `gamanga_archive_image_probe(in_ptr, in_len) -> *mut c_char`（v5：O(1) 探测 GRGB/JPEG/PNG/WebP/JXL/AVIF 头尺寸、格式与 EXIF Orientation，零像素解码）
- `gamanga_archive_image_compact_cover(in_ptr, in_len, max_side, quality, pass_through_max_bytes, out_ptr, out_len, out_cap) -> *mut c_char`（v5：封面单次缩解 + `fast_image_resize` + 白底合成 RGB JPEG，小图直传 `passthrough: true`）
- `gamanga_archive_image_decode_tiles(in_ptr, in_len, spec_json, out_ptr, out_len, out_cap) -> *mut c_char`（v5：条漫按条带流式分片解码，顺序 JPEG 走 `zune-jpeg 0.5.19` `scanline_output()`、非隔行 PNG 走 `png` `next_row()`，紧致打包返回连续 RGBA8888 与瓦片元数据）
- `gamanga_archive_image_descramble_to_rgba(in_ptr, in_len, ops_json, out_ptr, out_len, out_cap) -> *mut c_char`（v5：单步原生解码 + 分片重排/旋转直出 RGBA8888）
- `gamanga_archive_parse_propfind(xml_ptr, xml_len, request_url) -> *mut c_char`（v6：`quick-xml 0.43` 流式 WebDAV `PROPFIND` 解析，拒 DTD/XXE/外部实体，按 `propstat` 状态码屏蔽非 2xx 覆盖）
- `gamanga_archive_remote_zip_list(session_key, total_len, cb, ctx) -> *mut c_char`（v6：基于 256 KiB 对齐块 LRU 缓存与单次调用 `RangeReadCallback` 仅遍历 Central Directory 列出远端 ZIP/CBZ 条目）
- `gamanga_archive_remote_zip_read(session_key, total_len, entry_name, cb, ctx, out_ptr, out_len, out_cap) -> *mut c_char`（v6：按需 Range 读取远端 ZIP/CBZ 条目至原生缓冲）
- `gamanga_archive_remote_pdf_inspect(session_key, total_len, cb, ctx) -> *mut c_char`（v6：经 PDFium `FPDF_FILEACCESS` 按需 Range 探测远端 PDF 页数与元数据）
- `gamanga_archive_remote_pdf_render_rgba(session_key, total_len, page_index, max_side_px, cb, ctx, out_ptr, out_len, out_cap) -> *mut c_char`（v6：经 PDFium 按需 Range 渲染单页为 RGBA8888）
- `gamanga_archive_remote_evict(session_key) -> i32`（v6：释放指定远端会话的 Range 块缓存）
- `gamanga_archive_scan_tree(req_json) -> *mut c_char`（v6：Win32 `FindFirstFileExW(FindExInfoBasic, FIND_FIRST_EX_LARGE_FETCH)` 批量元数据枚举、全局复用本地/SMB 分级 `rayon` 线程池与 `blake3` `B3|` 增量指纹）
- `gamanga_archive_free_str(ptr)` / `gamanga_archive_free_buf(ptr, len, cap)`
