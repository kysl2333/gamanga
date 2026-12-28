//! DirectML execution provider attachment over a dedicated D3D12 Async Compute command queue.
//!
//! CONSTRAINT: ORT's default `DirectML` EP creates a `D3D12_COMMAND_LIST_TYPE_DIRECT` (3D/GFX)
//! queue, which contends directly with DWM, Skiko Direct3D, and Remote Desktop DXGI capture on
//! integrated UMA GPUs and can trigger Windows 2s TDR freezes. Creating an explicit
//! `D3D12_COMMAND_LIST_TYPE_COMPUTE` queue and attaching via
//! `OrtDmlApi::SessionOptionsAppendExecutionProvider_DML1` isolates ML compute onto the hardware
//! async compute engine without losing GPU throughput.

use ort::session::builder::SessionBuilder;
use std::path::Path;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum DmlQueueMode {
    Compute,
    Direct,
}

impl DmlQueueMode {
    pub(crate) fn from_env() -> Self {
        match std::env::var("GAMANGA_DML_QUEUE") {
            Ok(raw) => Self::parse(&raw),
            Err(_) => Self::Compute,
        }
    }

    pub(crate) fn parse(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "direct" | "gfx" | "3d" => Self::Direct,
            _ => Self::Compute,
        }
    }
}

/// Attempt to attach the DirectML execution provider using a dedicated D3D12
/// `D3D12_COMMAND_LIST_TYPE_COMPUTE` command queue via `OrtDmlApi::DML1`.
///
/// Returns `true` if `DML1` was successfully attached to `builder`, or `false` if the host
/// cannot create a compute-queue DirectML device (caller should fall back to standard DirectML).
pub(crate) fn try_append_compute_queue_dml(
    builder: &mut SessionBuilder,
    ort_dll_dir: Option<&Path>,
) -> bool {
    if DmlQueueMode::from_env() == DmlQueueMode::Direct {
        return false;
    }
    #[cfg(all(target_os = "windows", target_pointer_width = "64"))]
    {
        win64::try_append_compute_queue_dml(builder, ort_dll_dir)
    }
    #[cfg(not(all(target_os = "windows", target_pointer_width = "64")))]
    {
        let _ = (builder, ort_dll_dir);
        false
    }
}

/// Release the process-wide shared D3D12/DirectML context when all sessions are unloaded so
/// DirectML's internal allocator pools return VRAM to WDDM immediately.
pub(crate) fn reset_shared_dml_context() {
    #[cfg(all(target_os = "windows", target_pointer_width = "64"))]
    win64::reset_shared_dml_context();
}

#[cfg(all(target_os = "windows", target_pointer_width = "64"))]
mod win64 {
    use ort::session::builder::SessionBuilder;
    use ort::AsPointer;
    use std::ffi::c_void;
    use std::os::windows::ffi::OsStrExt;
    use std::path::Path;
    use std::sync::{Mutex, OnceLock};

    #[repr(C)]
    #[derive(Clone, Copy)]
    pub(super) struct Guid {
        pub data1: u32,
        pub data2: u16,
        pub data3: u16,
        pub data4: [u8; 8],
    }

    #[repr(C)]
    pub(super) struct D3D12CommandQueueDesc {
        pub list_type: i32,
        pub priority: i32,
        pub flags: u32,
        pub node_mask: u32,
    }

    #[repr(C)]
    struct DxgiAdapterDesc1 {
        description: [u16; 128],
        vendor_id: u32,
        device_id: u32,
        sub_sys_id: u32,
        revision: u32,
        dedicated_video_memory: usize,
        dedicated_system_memory: usize,
        shared_system_memory: usize,
        adapter_luid_low: u32,
        adapter_luid_high: i32,
        flags: u32,
    }

    // CONSTRAINT: Must match `OrtDmlApi` layout in ONNX Runtime `dml_provider_factory.h`:
    // slot 0 = SessionOptionsAppendExecutionProvider_DML
    // slot 1 = SessionOptionsAppendExecutionProvider_DML1
    #[repr(C)]
    pub(super) struct OrtDmlApi {
        pub append_ep_dml: Option<
            unsafe extern "system" fn(
                *mut ort::sys::OrtSessionOptions,
                i32,
            ) -> ort::sys::OrtStatusPtr,
        >,
        pub append_ep_dml1: Option<
            unsafe extern "system" fn(
                *mut ort::sys::OrtSessionOptions,
                *mut c_void,
                *mut c_void,
            ) -> ort::sys::OrtStatusPtr,
        >,
    }

    pub(super) const IID_IDXGIFACTORY1: Guid = Guid {
        data1: 0x770a_ae78,
        data2: 0xf26f,
        data3: 0x4dba,
        data4: [0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87],
    };
    pub(super) const IID_IDXGIFACTORY6: Guid = Guid {
        data1: 0xc1b6_694f,
        data2: 0xff09,
        data3: 0x44a9,
        data4: [0xb0, 0x3c, 0x77, 0x90, 0x0a, 0x0a, 0x1d, 0x17],
    };
    pub(super) const IID_IDXGIADAPTER1: Guid = Guid {
        data1: 0x2903_8f61,
        data2: 0x3839,
        data3: 0x4626,
        data4: [0x91, 0xfd, 0x08, 0x68, 0x79, 0x01, 0x1a, 0x05],
    };
    pub(super) const IID_ID3D12DEVICE: Guid = Guid {
        data1: 0x1898_19f1,
        data2: 0x1db6,
        data3: 0x4b57,
        data4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
    };
    pub(super) const IID_ID3D12COMMANDQUEUE: Guid = Guid {
        data1: 0x0ec8_70a6,
        data2: 0x5d7e,
        data3: 0x4c22,
        data4: [0x8c, 0xfc, 0x5b, 0xaa, 0xe0, 0x76, 0x16, 0xed],
    };
    pub(super) const IID_IDMLDEVICE: Guid = Guid {
        data1: 0x6dbd_6437,
        data2: 0x96fd,
        data3: 0x423f,
        data4: [0xa9, 0x8c, 0xae, 0x5e, 0x7c, 0x2a, 0x57, 0x3f],
    };

    pub(super) const D3D12_COMMAND_LIST_TYPE_COMPUTE: i32 = 2;
    pub(super) const D3D12_COMMAND_QUEUE_PRIORITY_NORMAL: i32 = 0;
    pub(super) const D3D12_COMMAND_QUEUE_FLAG_NONE: u32 = 0;
    pub(super) const D3D_FEATURE_LEVEL_11_0: u32 = 0xb000;
    pub(super) const ID3D12DEVICE_GET_DEVICE_REMOVED_REASON_SLOT: usize = 37;
    const DML_CREATE_DEVICE_FLAG_NONE: u32 = 0;
    const DXGI_ADAPTER_FLAG_SOFTWARE: u32 = 2;
    const DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE: u32 = 2;
    const LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR: u32 = 0x0000_0100;
    const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn LoadLibraryExW(
            lp_lib_file_name: *const u16,
            h_file: *mut c_void,
            dw_flags: u32,
        ) -> *mut c_void;
        fn GetProcAddress(h_module: *mut c_void, lp_proc_name: *const u8) -> *const c_void;
        fn FreeLibrary(h_lib_module: *mut c_void) -> i32;
    }

    type CreateDxgiFactory1Fn = unsafe extern "system" fn(*const Guid, *mut *mut c_void) -> i32;
    type D3D12CreateDeviceFn =
        unsafe extern "system" fn(*mut c_void, u32, *const Guid, *mut *mut c_void) -> i32;
    type DmlCreateDeviceFn =
        unsafe extern "system" fn(*mut c_void, u32, *const Guid, *mut *mut c_void) -> i32;
    type QueryInterfaceFn =
        unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32;
    type ReleaseFn = unsafe extern "system" fn(*mut c_void) -> u32;
    type EnumAdapters1Fn = unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32;
    type EnumAdapterByGpuPreferenceFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *const Guid, *mut *mut c_void) -> i32;
    type GetDesc1Fn = unsafe extern "system" fn(*mut c_void, *mut DxgiAdapterDesc1) -> i32;
    type CreateCommandQueueFn = unsafe extern "system" fn(
        *mut c_void,
        *const D3D12CommandQueueDesc,
        *const Guid,
        *mut *mut c_void,
    ) -> i32;
    type GetDeviceRemovedReasonFn = unsafe extern "system" fn(*mut c_void) -> i32;

    static CREATE_DXGI_FACTORY1: OnceLock<Option<CreateDxgiFactory1Fn>> = OnceLock::new();
    static D3D12_CREATE_DEVICE: OnceLock<Option<D3D12CreateDeviceFn>> = OnceLock::new();
    static DML_CREATE_DEVICE: OnceLock<DmlCreateDeviceFn> = OnceLock::new();
    static SHARED_DML_CTX: OnceLock<Mutex<Option<SharedDmlContext>>> = OnceLock::new();

    struct ComPtr(*mut c_void);

    // CONSTRAINT: Declare child COM objects before d3d12_device so Rust drops them in
    // reverse dependency order (IDMLDevice -> ID3D12CommandQueue -> ID3D12Device).
    struct SharedDmlContext {
        dml_device: ComPtr,
        queue: ComPtr,
        d3d12_device: ComPtr,
    }

    // CONSTRAINT: ID3D12Device, ID3D12CommandQueue, and IDMLDevice are free-threaded COM objects;
    // all access to the singleton slot is serialized via SHARED_DML_CTX Mutex.
    unsafe impl Send for SharedDmlContext {}

    fn shared_dml_ctx() -> &'static Mutex<Option<SharedDmlContext>> {
        SHARED_DML_CTX.get_or_init(|| Mutex::new(None))
    }

    unsafe fn is_d3d12_device_healthy(d3d12_device: *mut c_void) -> bool {
        if d3d12_device.is_null() {
            return false;
        }
        unsafe {
            let get_removed: GetDeviceRemovedReasonFn =
                std::mem::transmute(vtable_slot(d3d12_device, ID3D12DEVICE_GET_DEVICE_REMOVED_REASON_SLOT));
            get_removed(d3d12_device) == 0
        }
    }

    pub(super) fn reset_shared_dml_context() {
        let mut slot = shared_dml_ctx().lock().unwrap_or_else(|e| e.into_inner());
        *slot = None;
    }

    impl ComPtr {
        fn as_ptr(&self) -> *mut c_void {
            self.0
        }
    }

    impl Drop for ComPtr {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    let release: ReleaseFn = std::mem::transmute(vtable_slot(self.0, 2));
                    release(self.0);
                }
            }
        }
    }

    unsafe fn vtable_slot(com_ptr: *mut c_void, idx: usize) -> *const c_void {
        unsafe {
            let vtable = *(com_ptr as *const *const *const c_void);
            *vtable.add(idx)
        }
    }

    fn load_system_proc(dll_name: &str, proc_name: &[u8]) -> Option<*const c_void> {
        let wide: Vec<u16> = dll_name.encode_utf16().chain(std::iter::once(0)).collect();
        unsafe {
            let module = LoadLibraryExW(
                wide.as_ptr(),
                std::ptr::null_mut(),
                LOAD_LIBRARY_SEARCH_SYSTEM32,
            );
            if module.is_null() {
                return None;
            }
            let proc = GetProcAddress(module, proc_name.as_ptr());
            if proc.is_null() {
                FreeLibrary(module);
                None
            } else {
                Some(proc)
            }
        }
    }

    fn load_directml_create_device(ort_dll_dir: Option<&Path>) -> Option<DmlCreateDeviceFn> {
        // CONSTRAINT: DirectML.dll is bundled alongside onnxruntime.dll in the plugin directory;
        // LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR requires an absolute path on Win32.
        if let Some(dir) = ort_dll_dir {
            let raw_candidate = dir.join("DirectML.dll");
            let candidate = if raw_candidate.is_absolute() {
                raw_candidate
            } else {
                std::env::current_dir()
                    .map(|cwd| cwd.join(&raw_candidate))
                    .unwrap_or(raw_candidate)
            };
            if candidate.is_file() {
                let wide: Vec<u16> = candidate
                    .as_os_str()
                    .encode_wide()
                    .chain(std::iter::once(0))
                    .collect();
                unsafe {
                    let module = LoadLibraryExW(
                        wide.as_ptr(),
                        std::ptr::null_mut(),
                        LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32,
                    );
                    if !module.is_null() {
                        let proc = GetProcAddress(module, c"DMLCreateDevice".as_ptr().cast::<u8>());
                        if !proc.is_null() {
                            return Some(std::mem::transmute::<*const c_void, DmlCreateDeviceFn>(
                                proc,
                            ));
                        }
                        FreeLibrary(module);
                    }
                }
            }
        }
        let proc = load_system_proc("DirectML.dll", c"DMLCreateDevice".to_bytes_with_nul())?;
        unsafe { Some(std::mem::transmute::<*const c_void, DmlCreateDeviceFn>(proc)) }
    }

    fn get_create_dxgi_factory1() -> Option<CreateDxgiFactory1Fn> {
        *CREATE_DXGI_FACTORY1.get_or_init(|| {
            let proc = load_system_proc("dxgi.dll", c"CreateDXGIFactory1".to_bytes_with_nul())?;
            unsafe { Some(std::mem::transmute::<*const c_void, CreateDxgiFactory1Fn>(proc)) }
        })
    }

    fn get_d3d12_create_device() -> Option<D3D12CreateDeviceFn> {
        *D3D12_CREATE_DEVICE.get_or_init(|| {
            let proc = load_system_proc("d3d12.dll", c"D3D12CreateDevice".to_bytes_with_nul())?;
            unsafe { Some(std::mem::transmute::<*const c_void, D3D12CreateDeviceFn>(proc)) }
        })
    }

    fn get_dml_create_device(ort_dll_dir: Option<&Path>) -> Option<DmlCreateDeviceFn> {
        // CONSTRAINT: Only cache a successfully resolved function pointer so an early probe before
        // `gamanga_ai_init` supplies `ort_dll_dir` never poisons subsequent DirectML lookups.
        if let Some(&func) = DML_CREATE_DEVICE.get() {
            return Some(func);
        }
        let func = load_directml_create_device(ort_dll_dir)?;
        let _ = DML_CREATE_DEVICE.set(func);
        Some(func)
    }

    unsafe fn is_hardware_adapter(adapter1: *mut c_void) -> bool {
        unsafe {
            let get_desc1: GetDesc1Fn = std::mem::transmute(vtable_slot(adapter1, 10));
            let mut desc: DxgiAdapterDesc1 = std::mem::zeroed();
            if get_desc1(adapter1, &mut desc) < 0 {
                return false;
            }
            if (desc.flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0 {
                return false;
            }
            desc.dedicated_video_memory != 0 || desc.shared_system_memory != 0
        }
    }

    fn select_high_performance_adapter() -> Option<ComPtr> {
        let create_factory = get_create_dxgi_factory1()?;
        unsafe {
            let mut factory1_raw: *mut c_void = std::ptr::null_mut();
            if create_factory(&IID_IDXGIFACTORY1, &mut factory1_raw) < 0 || factory1_raw.is_null()
            {
                return None;
            }
            let factory1 = ComPtr(factory1_raw);

            // Prefer IDXGIFactory6::EnumAdapterByGpuPreference(HIGH_PERFORMANCE, vtable slot 29)
            // to match DirectML PerformancePreference::HighPerformance on hybrid laptops.
            let qi: QueryInterfaceFn = std::mem::transmute(vtable_slot(factory1.as_ptr(), 0));
            let mut factory6_raw: *mut c_void = std::ptr::null_mut();
            if qi(factory1.as_ptr(), &IID_IDXGIFACTORY6, &mut factory6_raw) >= 0
                && !factory6_raw.is_null()
            {
                let factory6 = ComPtr(factory6_raw);
                let enum_pref: EnumAdapterByGpuPreferenceFn =
                    std::mem::transmute(vtable_slot(factory6.as_ptr(), 29));
                for idx in 0..16u32 {
                    let mut adapter_raw: *mut c_void = std::ptr::null_mut();
                    if enum_pref(
                        factory6.as_ptr(),
                        idx,
                        DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                        &IID_IDXGIADAPTER1,
                        &mut adapter_raw,
                    ) < 0
                        || adapter_raw.is_null()
                    {
                        break;
                    }
                    let adapter = ComPtr(adapter_raw);
                    if is_hardware_adapter(adapter.as_ptr()) {
                        return Some(adapter);
                    }
                }
            }

            let enum_adapters1: EnumAdapters1Fn =
                std::mem::transmute(vtable_slot(factory1.as_ptr(), 12));
            for idx in 0..16u32 {
                let mut adapter_raw: *mut c_void = std::ptr::null_mut();
                if enum_adapters1(factory1.as_ptr(), idx, &mut adapter_raw) < 0
                    || adapter_raw.is_null()
                {
                    break;
                }
                let adapter = ComPtr(adapter_raw);
                if is_hardware_adapter(adapter.as_ptr()) {
                    return Some(adapter);
                }
            }
            None
        }
    }

    fn create_shared_dml_context(ort_dll_dir: Option<&Path>) -> Option<SharedDmlContext> {
        let d3d12_create_device = get_d3d12_create_device()?;
        let dml_create_device = get_dml_create_device(ort_dll_dir)?;
        let adapter = select_high_performance_adapter()?;

        unsafe {
            let mut d3d12_device_raw: *mut c_void = std::ptr::null_mut();
            if d3d12_create_device(
                adapter.as_ptr(),
                D3D_FEATURE_LEVEL_11_0,
                &IID_ID3D12DEVICE,
                &mut d3d12_device_raw,
            ) < 0
                || d3d12_device_raw.is_null()
            {
                return None;
            }
            let d3d12_device = ComPtr(d3d12_device_raw);

            // ID3D12Device::CreateCommandQueue is at vtable slot 8.
            let create_queue: CreateCommandQueueFn =
                std::mem::transmute(vtable_slot(d3d12_device.as_ptr(), 8));
            let queue_desc = D3D12CommandQueueDesc {
                list_type: D3D12_COMMAND_LIST_TYPE_COMPUTE,
                priority: D3D12_COMMAND_QUEUE_PRIORITY_NORMAL,
                flags: D3D12_COMMAND_QUEUE_FLAG_NONE,
                node_mask: 0,
            };
            let mut queue_raw: *mut c_void = std::ptr::null_mut();
            if create_queue(
                d3d12_device.as_ptr(),
                &queue_desc,
                &IID_ID3D12COMMANDQUEUE,
                &mut queue_raw,
            ) < 0
                || queue_raw.is_null()
            {
                return None;
            }
            let queue = ComPtr(queue_raw);

            let mut dml_device_raw: *mut c_void = std::ptr::null_mut();
            if dml_create_device(
                d3d12_device.as_ptr(),
                DML_CREATE_DEVICE_FLAG_NONE,
                &IID_IDMLDEVICE,
                &mut dml_device_raw,
            ) < 0
                || dml_device_raw.is_null()
            {
                return None;
            }
            let dml_device = ComPtr(dml_device_raw);

            Some(SharedDmlContext {
                d3d12_device,
                queue,
                dml_device,
            })
        }
    }

    pub(super) fn try_append_compute_queue_dml(
        builder: &mut SessionBuilder,
        ort_dll_dir: Option<&Path>,
    ) -> bool {
        // CONSTRAINT: Share a single ID3D12Device + COMPUTE ID3D12CommandQueue + IDMLDevice
        // across all ORT DirectML sessions (OCR det/rec/inpaint, panel, upscale) to prevent
        // duplicate DirectML allocator pools and WDDM queue contention on UMA iGPUs.
        let mut slot = shared_dml_ctx().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(ctx) = slot.as_ref() {
            if !unsafe { is_d3d12_device_healthy(ctx.d3d12_device.as_ptr()) } {
                *slot = None;
            }
        }
        if slot.is_none() {
            *slot = create_shared_dml_context(ort_dll_dir);
        }
        let Some(ctx) = slot.as_ref() else {
            return false;
        };

        unsafe {
            let ort_api = ort::api();
            let mut dml_api_raw: *const c_void = std::ptr::null();
            let get_ep_status = (ort_api.GetExecutionProviderApi)(
                c"DML".as_ptr(),
                ort::sys::ORT_API_VERSION,
                &mut dml_api_raw,
            );
            if !get_ep_status.0.is_null() {
                (ort_api.ReleaseStatus)(get_ep_status.0);
                return false;
            }
            if dml_api_raw.is_null() {
                return false;
            }
            let dml_api = &*(dml_api_raw as *const OrtDmlApi);
            let Some(append_dml1) = dml_api.append_ep_dml1 else {
                return false;
            };

            let append_status = append_dml1(
                builder.ptr_mut().cast::<ort::sys::OrtSessionOptions>(),
                ctx.dml_device.as_ptr(),
                ctx.queue.as_ptr(),
            );
            if !append_status.0.is_null() {
                (ort_api.ReleaseStatus)(append_status.0);
                if !is_d3d12_device_healthy(ctx.d3d12_device.as_ptr()) {
                    *slot = None;
                }
                return false;
            }

            // CONSTRAINT: ORT retains its own strong COM references to dml_device and queue
            // for each session's lifetime while the singleton slot keeps one shared owner until unload_all.
            true
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dml_queue_mode_parses_compute_default_and_direct_override() {
        assert_eq!(DmlQueueMode::parse(""), DmlQueueMode::Compute);
        assert_eq!(DmlQueueMode::parse("compute"), DmlQueueMode::Compute);
        assert_eq!(DmlQueueMode::parse("direct"), DmlQueueMode::Direct);
        assert_eq!(DmlQueueMode::parse("GFX"), DmlQueueMode::Direct);
        assert_eq!(DmlQueueMode::parse("3d"), DmlQueueMode::Direct);
    }

    #[cfg(all(target_os = "windows", target_pointer_width = "64"))]
    #[test]
    fn d3d12_and_dml_abi_layouts_match_win64_sdk() {
        use super::win64::*;
        use std::mem::{align_of, size_of};

        assert_eq!(size_of::<Guid>(), 16);
        assert_eq!(align_of::<Guid>(), 4);
        assert_eq!(size_of::<D3D12CommandQueueDesc>(), 16);
        assert_eq!(align_of::<D3D12CommandQueueDesc>(), 4);
        assert_eq!(size_of::<OrtDmlApi>(), 16);
        assert_eq!(D3D12_COMMAND_LIST_TYPE_COMPUTE, 2);
        assert_eq!(D3D12_COMMAND_QUEUE_PRIORITY_NORMAL, 0);
        assert_eq!(D3D12_COMMAND_QUEUE_FLAG_NONE, 0);
        assert_eq!(D3D_FEATURE_LEVEL_11_0, 0xb000);
        assert_eq!(ID3D12DEVICE_GET_DEVICE_REMOVED_REASON_SLOT, 37);
        assert_eq!(IID_ID3D12DEVICE.data1, 0x1898_19f1);
        assert_eq!(IID_ID3D12COMMANDQUEUE.data1, 0x0ec8_70a6);
        assert_eq!(IID_IDMLDEVICE.data1, 0x6dbd_6437);
    }
}
