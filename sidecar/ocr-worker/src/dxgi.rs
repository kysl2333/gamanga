//! Unified DXGI 1.6 hardware GPU adapter inspection and D3D12 UMA architecture detection.

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GpuAdapterInfo {
    pub vendor_id: u32,
    pub dedicated_bytes: u64,
    pub shared_bytes: u64,
    pub available_local_bytes: Option<u64>,
    pub is_integrated_uma: bool,
    pub description: String,
}

const MIB: u64 = 1024 * 1024;
const LOW_DEDICATED_UMA_MAX_BYTES: u64 = 512 * MIB;
const MID_DEDICATED_UMA_MAX_BYTES: u64 = 2560 * MIB;

/// Classify whether a hardware DXGI adapter is a unified-memory integrated GPU (iGPU/APU).
///
/// CONSTRAINT: Prefer the hardware truth from `D3D12_FEATURE_ARCHITECTURE1.UMA` (falling back
/// to `D3D12_FEATURE_ARCHITECTURE.UMA`). Only when D3D12 device probing is unavailable do we fall
/// back to pure memory-ratio heuristics, with zero GPU vendor/model name lists.
pub fn classify_integrated_uma(
    d3d12_uma: Option<bool>,
    dedicated_bytes: u64,
    shared_bytes: u64,
) -> bool {
    if let Some(uma) = d3d12_uma {
        return uma;
    }
    if dedicated_bytes <= LOW_DEDICATED_UMA_MAX_BYTES {
        return true;
    }
    dedicated_bytes <= MID_DEDICATED_UMA_MAX_BYTES
        && shared_bytes >= dedicated_bytes.saturating_mul(2)
}

#[cfg(all(target_os = "windows", target_pointer_width = "64"))]
mod win64 {
    use super::{classify_integrated_uma, GpuAdapterInfo};
    use std::collections::HashMap;
    use std::ffi::c_void;
    use std::sync::{Mutex, OnceLock};

    #[repr(C)]
    struct Guid {
        data1: u32,
        data2: u16,
        data3: u16,
        data4: [u8; 8],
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

    #[repr(C)]
    struct DxgiQueryVideoMemoryInfo {
        budget: u64,
        current_usage: u64,
        available_for_reservation: u64,
        current_reservation: u64,
    }

    #[repr(C)]
    pub(super) struct D3D12FeatureDataArchitecture1 {
        pub node_index: u32,
        pub tile_based_renderer: i32,
        pub uma: i32,
        pub cache_coherent_uma: i32,
        pub isolated_mmu: i32,
    }

    #[repr(C)]
    pub(super) struct D3D12FeatureDataArchitecture {
        pub node_index: u32,
        pub tile_based_renderer: i32,
        pub uma: i32,
        pub cache_coherent_uma: i32,
    }

    const IID_IDXGIFACTORY1: Guid = Guid {
        data1: 0x770a_ae78,
        data2: 0xf26f,
        data3: 0x4dba,
        data4: [0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87],
    };
    const IID_IDXGIFACTORY6: Guid = Guid {
        data1: 0xc1b6_694f,
        data2: 0xff09,
        data3: 0x44a9,
        data4: [0xb0, 0x3c, 0x77, 0x90, 0x0a, 0x0a, 0x1d, 0x17],
    };
    const IID_IDXGIADAPTER3: Guid = Guid {
        data1: 0x6459_67a4,
        data2: 0x1392,
        data3: 0x4310,
        data4: [0xa7, 0x98, 0x80, 0x53, 0xce, 0x3e, 0x93, 0xfd],
    };
    const IID_ID3D12DEVICE: Guid = Guid {
        data1: 0x1898_19f1,
        data2: 0x1db6,
        data3: 0x4b57,
        data4: [0xbe, 0x54, 0x18, 0x21, 0x33, 0x9b, 0x85, 0xf7],
    };

    const DXGI_ADAPTER_FLAG_SOFTWARE: u32 = 2;
    const DXGI_MEMORY_SEGMENT_GROUP_LOCAL: u32 = 0;
    const DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE: u32 = 2;
    const D3D_FEATURE_LEVEL_11_0: u32 = 0xb000;
    pub(super) const ID3D12DEVICE_CHECK_FEATURE_SUPPORT_SLOT: usize = 13;
    const D3D12_FEATURE_ARCHITECTURE: u32 = 0;
    const D3D12_FEATURE_ARCHITECTURE1: u32 = 16;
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
    type CheckFeatureSupportFn =
        unsafe extern "system" fn(*mut c_void, u32, *mut c_void, u32) -> i32;
    type QueryInterfaceFn =
        unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32;
    type ReleaseFn = unsafe extern "system" fn(*mut c_void) -> u32;
    type EnumAdapters1Fn = unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32;
    type EnumAdapterByGpuPreferenceFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *const Guid, *mut *mut c_void) -> i32;
    type GetDesc1Fn = unsafe extern "system" fn(*mut c_void, *mut DxgiAdapterDesc1) -> i32;
    type QueryVideoMemoryInfoFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *mut DxgiQueryVideoMemoryInfo) -> i32;

    type UmaCacheMap = HashMap<(u32, i32), Option<bool>>;

    static CREATE_DXGI_FACTORY1: OnceLock<Option<CreateDxgiFactory1Fn>> = OnceLock::new();
    static D3D12_CREATE_DEVICE: OnceLock<Option<D3D12CreateDeviceFn>> = OnceLock::new();
    static D3D12_UMA_BY_LUID: OnceLock<Mutex<UmaCacheMap>> = OnceLock::new();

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

    fn uma_cache() -> &'static Mutex<UmaCacheMap> {
        D3D12_UMA_BY_LUID.get_or_init(|| Mutex::new(HashMap::new()))
    }

    unsafe fn vtable_slot(com_ptr: *mut c_void, idx: usize) -> *const c_void {
        unsafe {
            let vtable = *(com_ptr as *const *const *const c_void);
            *vtable.add(idx)
        }
    }

    unsafe fn com_release(com_ptr: *mut c_void) {
        if !com_ptr.is_null() {
            unsafe {
                let release: ReleaseFn = std::mem::transmute(vtable_slot(com_ptr, 2));
                release(com_ptr);
            }
        }
    }

    unsafe fn query_d3d12_adapter_uma(adapter: *mut c_void, luid: (u32, i32)) -> Option<bool> {
        if let Some(&cached) = uma_cache().lock().unwrap_or_else(|e| e.into_inner()).get(&luid) {
            return cached;
        }
        let create_device = match get_d3d12_create_device() {
            Some(f) => f,
            None => {
                uma_cache()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(luid, None);
                return None;
            }
        };
        unsafe {
            let mut dev: *mut c_void = std::ptr::null_mut();
            if create_device(adapter, D3D_FEATURE_LEVEL_11_0, &IID_ID3D12DEVICE, &mut dev) < 0
                || dev.is_null()
            {
                uma_cache()
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .insert(luid, None);
                return None;
            }
            let check: CheckFeatureSupportFn =
                std::mem::transmute(vtable_slot(dev, ID3D12DEVICE_CHECK_FEATURE_SUPPORT_SLOT));
            let mut arch1: D3D12FeatureDataArchitecture1 = std::mem::zeroed();
            let result = if check(
                dev,
                D3D12_FEATURE_ARCHITECTURE1,
                (&mut arch1 as *mut D3D12FeatureDataArchitecture1).cast::<c_void>(),
                std::mem::size_of::<D3D12FeatureDataArchitecture1>() as u32,
            ) >= 0
            {
                Some(arch1.uma != 0)
            } else {
                let mut arch0: D3D12FeatureDataArchitecture = std::mem::zeroed();
                if check(
                    dev,
                    D3D12_FEATURE_ARCHITECTURE,
                    (&mut arch0 as *mut D3D12FeatureDataArchitecture).cast::<c_void>(),
                    std::mem::size_of::<D3D12FeatureDataArchitecture>() as u32,
                ) >= 0
                {
                    Some(arch0.uma != 0)
                } else {
                    None
                }
            };
            com_release(dev);
            uma_cache()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(luid, result);
            result
        }
    }

    fn decode_desc_string(raw: &[u16; 128]) -> String {
        let len = raw.iter().position(|&c| c == 0).unwrap_or(raw.len());
        String::from_utf16_lossy(&raw[..len]).trim().to_string()
    }

    unsafe fn inspect_adapter3(adapter3: *mut c_void) -> Option<GpuAdapterInfo> {
        unsafe {
            let get_desc1: GetDesc1Fn = std::mem::transmute(vtable_slot(adapter3, 10));
            let mut desc: DxgiAdapterDesc1 = std::mem::zeroed();
            if get_desc1(adapter3, &mut desc) < 0 {
                return None;
            }
            if (desc.flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0 {
                return None;
            }
            let dedicated = desc.dedicated_video_memory as u64;
            let shared = desc.shared_system_memory as u64;
            if dedicated == 0 && shared == 0 {
                return None;
            }
            let query_mem: QueryVideoMemoryInfoFn = std::mem::transmute(vtable_slot(adapter3, 14));
            let mut info: DxgiQueryVideoMemoryInfo = std::mem::zeroed();
            let available_local_bytes =
                if query_mem(adapter3, 0, DXGI_MEMORY_SEGMENT_GROUP_LOCAL, &mut info) >= 0 {
                    Some(info.budget.saturating_sub(info.current_usage))
                } else {
                    None
                };
            let description = decode_desc_string(&desc.description);
            let luid = (desc.adapter_luid_low, desc.adapter_luid_high);
            let d3d12_uma = query_d3d12_adapter_uma(adapter3, luid);
            let is_integrated_uma = classify_integrated_uma(d3d12_uma, dedicated, shared);
            Some(GpuAdapterInfo {
                vendor_id: desc.vendor_id,
                dedicated_bytes: dedicated,
                shared_bytes: shared,
                available_local_bytes,
                is_integrated_uma,
                description,
            })
        }
    }

    pub(super) fn query_primary_gpu_adapter() -> Option<GpuAdapterInfo> {
        // CONSTRAINT: Prefer IDXGIFactory6::EnumAdapterByGpuPreference(HIGH_PERFORMANCE, vtable slot 29)
        // so probes match DirectML PerformancePreference::HighPerformance on hybrid laptops.
        let create_factory = get_create_dxgi_factory1()?;
        unsafe {
            let mut factory1: *mut c_void = std::ptr::null_mut();
            if create_factory(&IID_IDXGIFACTORY1, &mut factory1) < 0 || factory1.is_null() {
                return None;
            }
            let qi: QueryInterfaceFn = std::mem::transmute(vtable_slot(factory1, 0));
            let mut factory6: *mut c_void = std::ptr::null_mut();
            if qi(factory1, &IID_IDXGIFACTORY6, &mut factory6) >= 0 && !factory6.is_null() {
                let enum_pref: EnumAdapterByGpuPreferenceFn =
                    std::mem::transmute(vtable_slot(factory6, 29));
                for idx in 0..16u32 {
                    let mut adapter3: *mut c_void = std::ptr::null_mut();
                    if enum_pref(
                        factory6,
                        idx,
                        DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                        &IID_IDXGIADAPTER3,
                        &mut adapter3,
                    ) < 0
                        || adapter3.is_null()
                    {
                        break;
                    }
                    let result = inspect_adapter3(adapter3);
                    com_release(adapter3);
                    if result.is_some() {
                        com_release(factory6);
                        com_release(factory1);
                        return result;
                    }
                }
                com_release(factory6);
            }

            // Fallback to IDXGIFactory1::EnumAdapters1 on older Windows builds.
            let enum_adapters1: EnumAdapters1Fn = std::mem::transmute(vtable_slot(factory1, 12));
            let mut best: Option<GpuAdapterInfo> = None;
            for idx in 0..16u32 {
                let mut adapter1: *mut c_void = std::ptr::null_mut();
                if enum_adapters1(factory1, idx, &mut adapter1) < 0 || adapter1.is_null() {
                    break;
                }
                let qi_a: QueryInterfaceFn = std::mem::transmute(vtable_slot(adapter1, 0));
                let mut adapter3: *mut c_void = std::ptr::null_mut();
                if qi_a(adapter1, &IID_IDXGIADAPTER3, &mut adapter3) >= 0 && !adapter3.is_null() {
                    if let Some(candidate) = inspect_adapter3(adapter3) {
                        let replace = match &best {
                            None => true,
                            Some(cur) => candidate.dedicated_bytes > cur.dedicated_bytes,
                        };
                        if replace {
                            best = Some(candidate);
                        }
                    }
                    com_release(adapter3);
                }
                com_release(adapter1);
            }
            com_release(factory1);
            best
        }
    }
}

#[cfg(not(all(target_os = "windows", target_pointer_width = "64")))]
mod win64 {
    use super::GpuAdapterInfo;

    pub(super) fn query_primary_gpu_adapter() -> Option<GpuAdapterInfo> {
        None
    }
}

pub fn query_primary_gpu_adapter() -> Option<GpuAdapterInfo> {
    win64::query_primary_gpu_adapter()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_uma_from_d3d12_truth_with_memory_ratio_fallback() {
        // D3D12 hardware truth always wins regardless of VRAM carve-out size or vendor.
        assert!(classify_integrated_uma(Some(true), 16 * 1024 * MIB, 24 * 1024 * MIB));
        assert!(classify_integrated_uma(Some(true), 128 * MIB, 8 * 1024 * MIB));
        assert!(!classify_integrated_uma(Some(false), 2048 * MIB, 16 * 1024 * MIB));
        assert!(!classify_integrated_uma(Some(false), 512 * MIB, 16 * 1024 * MIB));
        assert!(!classify_integrated_uma(Some(false), 12 * 1024 * MIB, 16 * 1024 * MIB));

        // Pure numeric fallback when D3D12 probing is unavailable.
        assert!(classify_integrated_uma(None, 0, 16 * 1024 * MIB));
        assert!(classify_integrated_uma(None, 512 * MIB, 8 * 1024 * MIB));
        assert!(classify_integrated_uma(None, 2048 * MIB, 8 * 1024 * MIB));
        assert!(!classify_integrated_uma(None, 2048 * MIB, 3072 * MIB));
        assert!(!classify_integrated_uma(None, 8192 * MIB, 16 * 1024 * MIB));
    }

    #[cfg(all(target_os = "windows", target_pointer_width = "64"))]
    #[test]
    fn d3d12_architecture_abi_layouts_match_win64_sdk() {
        use super::win64::*;
        use std::mem::{offset_of, size_of};

        assert_eq!(size_of::<D3D12FeatureDataArchitecture1>(), 20);
        assert_eq!(offset_of!(D3D12FeatureDataArchitecture1, uma), 8);
        assert_eq!(size_of::<D3D12FeatureDataArchitecture>(), 16);
        assert_eq!(offset_of!(D3D12FeatureDataArchitecture, uma), 8);
        assert_eq!(ID3D12DEVICE_CHECK_FEATURE_SUPPORT_SLOT, 13);
    }
}
