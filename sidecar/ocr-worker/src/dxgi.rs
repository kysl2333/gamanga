//! Unified DXGI 1.6 hardware GPU adapter inspection and UMA integrated GPU classification.

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct GpuAdapterInfo {
    pub vendor_id: u32,
    pub dedicated_bytes: u64,
    pub shared_bytes: u64,
    pub available_local_bytes: Option<u64>,
    pub is_integrated_uma: bool,
    pub description: String,
}

pub const VENDOR_AMD: u32 = 0x1002;
pub const VENDOR_INTEL: u32 = 0x8086;
#[cfg(test)]
pub const VENDOR_NVIDIA: u32 = 0x10DE;

const MIB: u64 = 1024 * 1024;
const LOW_DEDICATED_UMA_MAX_BYTES: u64 = 512 * MIB;
const MID_DEDICATED_UMA_MAX_BYTES: u64 = 2560 * MIB;
const HIGH_DEDICATED_APU_UMA_MAX_BYTES: u64 = 16 * 1024 * MIB;

fn has_ascii_token(lower: &str, token: &str) -> bool {
    lower
        .split(|c: char| !c.is_ascii_alphanumeric())
        .any(|part| part == token)
}

fn is_amd_discrete_rx(lower: &str) -> bool {
    let tokens: Vec<&str> = lower
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|t| !t.is_empty())
        .collect();
    tokens.windows(2).any(|w| {
        w[0] == "rx" && w[1].len() >= 3 && w[1].bytes().take(3).all(|b| b.is_ascii_digit())
    })
}

fn is_amd_apu_name(lower: &str) -> bool {
    if lower.contains("radeon(tm) graphics")
        || lower.contains("radeon graphics")
        || lower.contains("vega ")
        || lower.contains("8040s")
        || lower.contains("8050s")
        || lower.contains("8060s")
    {
        return true;
    }
    const APU_TOKENS: [&str; 12] = [
        "610m", "660m", "680m", "740m", "760m", "780m", "820m", "840m", "860m", "880m", "890m",
        "vega",
    ];
    APU_TOKENS.iter().any(|t| has_ascii_token(lower, t))
}

fn is_intel_discrete_arc(description: &str) -> bool {
    let lower = description.to_ascii_lowercase();
    if !lower.contains("arc") {
        return false;
    }
    // Intel Arc A/B-series discrete GPUs carry model tokens such as A380/A770/B580 (or Pro A/B);
    // Arrow/Lunar/Meteor Lake iGPUs show "Arc(TM) Graphics" or "Arc 130V/140V/140T".
    let bytes = lower.as_bytes();
    for i in 0..bytes.len() {
        let ch = bytes[i];
        if (ch == b'a' || ch == b'b') && (i == 0 || !bytes[i - 1].is_ascii_alphanumeric()) {
            let digits = bytes[i + 1..].iter().take_while(|b| b.is_ascii_digit()).count();
            if digits >= 3 {
                return true;
            }
        }
    }
    false
}

/// Classify whether a hardware DXGI adapter is a unified-memory integrated GPU (iGPU/APU).
///
/// CONSTRAINT: On Windows UMA systems (AMD APU / Intel UHD / Iris Xe / Arc iGPU),
/// `IDXGIAdapter3::QueryVideoMemoryInfo(LOCAL)` returns a shared system-RAM budget (~50% RAM)
/// rather than the small BIOS carve-out, so callers must distinguish UMA from discrete VRAM.
pub fn classify_integrated_uma(
    vendor_id: u32,
    dedicated_bytes: u64,
    shared_bytes: u64,
    description: &str,
) -> bool {
    if dedicated_bytes <= LOW_DEDICATED_UMA_MAX_BYTES {
        return true;
    }
    let lower = description.to_ascii_lowercase();
    if vendor_id == VENDOR_INTEL {
        return dedicated_bytes <= MID_DEDICATED_UMA_MAX_BYTES && !is_intel_discrete_arc(&lower);
    }
    if vendor_id == VENDOR_AMD {
        if is_amd_discrete_rx(&lower) {
            return false;
        }
        if is_amd_apu_name(&lower) && dedicated_bytes <= HIGH_DEDICATED_APU_UMA_MAX_BYTES {
            return true;
        }
        return dedicated_bytes <= MID_DEDICATED_UMA_MAX_BYTES
            && shared_bytes >= dedicated_bytes.saturating_mul(2);
    }
    false
}

#[cfg(all(target_os = "windows", target_pointer_width = "64"))]
mod win64 {
    use super::{classify_integrated_uma, GpuAdapterInfo};
    use std::ffi::c_void;
    use std::sync::OnceLock;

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

    const DXGI_ADAPTER_FLAG_SOFTWARE: u32 = 2;
    const DXGI_MEMORY_SEGMENT_GROUP_LOCAL: u32 = 0;
    const DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE: u32 = 2;
    const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn LoadLibraryExW(
            lp_lib_file_name: *const u16,
            h_file: *mut c_void,
            dw_flags: u32,
        ) -> *mut c_void;
        fn GetProcAddress(h_module: *mut c_void, lp_proc_name: *const u8) -> *const c_void;
    }

    type CreateDxgiFactory1Fn = unsafe extern "system" fn(*const Guid, *mut *mut c_void) -> i32;
    type QueryInterfaceFn =
        unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32;
    type ReleaseFn = unsafe extern "system" fn(*mut c_void) -> u32;
    type EnumAdapters1Fn = unsafe extern "system" fn(*mut c_void, u32, *mut *mut c_void) -> i32;
    type EnumAdapterByGpuPreferenceFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *const Guid, *mut *mut c_void) -> i32;
    type GetDesc1Fn = unsafe extern "system" fn(*mut c_void, *mut DxgiAdapterDesc1) -> i32;
    type QueryVideoMemoryInfoFn =
        unsafe extern "system" fn(*mut c_void, u32, u32, *mut DxgiQueryVideoMemoryInfo) -> i32;

    static CREATE_DXGI_FACTORY1: OnceLock<Option<CreateDxgiFactory1Fn>> = OnceLock::new();

    fn get_create_dxgi_factory1() -> Option<CreateDxgiFactory1Fn> {
        *CREATE_DXGI_FACTORY1.get_or_init(|| {
            let dll_name: [u16; 9] = [
                b'd' as u16, b'x' as u16, b'g' as u16, b'i' as u16, b'.' as u16,
                b'd' as u16, b'l' as u16, b'l' as u16, 0,
            ];
            unsafe {
                let module = LoadLibraryExW(
                    dll_name.as_ptr(),
                    std::ptr::null_mut(),
                    LOAD_LIBRARY_SEARCH_SYSTEM32,
                );
                if module.is_null() {
                    return None;
                }
                let proc = GetProcAddress(module, c"CreateDXGIFactory1".as_ptr().cast::<u8>());
                if proc.is_null() {
                    return None;
                }
                Some(std::mem::transmute::<*const c_void, CreateDxgiFactory1Fn>(proc))
            }
        })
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
            let is_integrated_uma = classify_integrated_uma(desc.vendor_id, dedicated, shared, &description);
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
    fn classifies_intel_amd_and_nvidia_adapters_accurately() {
        // Intel UHD / Iris Xe 128 MB carve-out
        assert!(classify_integrated_uma(VENDOR_INTEL, 128 * MIB, 16 * 1024 * MIB, "Intel(R) UHD Graphics 770"));
        assert!(classify_integrated_uma(VENDOR_INTEL, 0, 16 * 1024 * MIB, "Intel(R) Iris(R) Xe Graphics"));
        // Intel Arrow/Lunar Lake Arc integrated graphics
        assert!(classify_integrated_uma(VENDOR_INTEL, 128 * MIB, 16 * 1024 * MIB, "Intel(R) Arc(TM) 140V GPU"));
        assert!(classify_integrated_uma(VENDOR_INTEL, 1024 * MIB, 16 * 1024 * MIB, "Intel(R) Arc(TM) Graphics"));
        // Intel discrete Arc A770 / B580
        assert!(!classify_integrated_uma(VENDOR_INTEL, 16 * 1024 * MIB, 16 * 1024 * MIB, "Intel(R) Arc(TM) A770 Graphics"));
        assert!(!classify_integrated_uma(VENDOR_INTEL, 2048 * MIB, 16 * 1024 * MIB, "Intel(R) Arc(TM) A310"));
        // AMD Ryzen APU 2021 MB UMA carve-out with 16 GB shared memory
        assert!(classify_integrated_uma(VENDOR_AMD, 2021 * MIB, 16 * 1024 * MIB, "AMD Radeon(TM) Graphics"));
        // AMD 8 GB RAM APU (2 GB UMA + 3 GB shared)
        assert!(classify_integrated_uma(VENDOR_AMD, 2048 * MIB, 3072 * MIB, "AMD Radeon(TM) Graphics"));
        // AMD 4 GB / 8 GB UMA Ryzen AI APU
        assert!(classify_integrated_uma(VENDOR_AMD, 4096 * MIB, 16 * 1024 * MIB, "AMD Radeon 890M Graphics"));
        assert!(classify_integrated_uma(VENDOR_AMD, 8192 * MIB, 16 * 1024 * MIB, "AMD Radeon 890M Graphics"));
        assert!(classify_integrated_uma(VENDOR_AMD, 8192 * MIB, 24 * 1024 * MIB, "AMD Radeon(TM) 8060S Graphics"));
        // AMD 2 GB discrete RX 550 must stay discrete
        assert!(!classify_integrated_uma(VENDOR_AMD, 2048 * MIB, 16 * 1024 * MIB, "Radeon RX 550 Series"));
        // AMD 512 MB legacy APU
        assert!(classify_integrated_uma(VENDOR_AMD, 512 * MIB, 8 * 1024 * MIB, "AMD Radeon(TM) Vega 8 Graphics"));
        // AMD RX 6600 discrete 8 GB GPU
        assert!(!classify_integrated_uma(VENDOR_AMD, 8192 * MIB, 16 * 1024 * MIB, "AMD Radeon RX 6600"));
        // NVIDIA RTX 4060 discrete 8 GB GPU
        assert!(!classify_integrated_uma(VENDOR_NVIDIA, 8192 * MIB, 16 * 1024 * MIB, "NVIDIA GeForce RTX 4060"));
    }
}
