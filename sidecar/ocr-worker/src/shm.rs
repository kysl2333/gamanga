use anyhow::{anyhow, Result};

const MAX_SHM_INPUT_BYTES: usize = 64 * 1024 * 1024;
const MAX_SHM_OUTPUT_BYTES: usize = 192 * 1024 * 1024;
const SHM_NAME_PREFIX: &str = "Local\\gamanga_ai_";
const MAX_SHM_NAME_LEN: usize = 128;

fn validate_shm_name(name: &str) -> Result<Vec<u16>> {
    if name.is_empty() || name.len() > MAX_SHM_NAME_LEN {
        return Err(anyhow!("Invalid shared memory name length"));
    }
    if name.contains('\0') || !name.starts_with(SHM_NAME_PREFIX) {
        return Err(anyhow!("Shared memory name rejected by namespace guard"));
    }
    let mut wide: Vec<u16> = name.encode_utf16().collect();
    wide.push(0);
    Ok(wide)
}

#[cfg(windows)]
mod imp {
    use super::*;
    use std::ffi::c_void;
    use std::ptr;
    use std::slice;

    const FILE_MAP_WRITE: u32 = 0x0002;
    const FILE_MAP_READ: u32 = 0x0004;

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn OpenFileMappingW(
            dw_desired_access: u32,
            b_inherit_handle: i32,
            lp_name: *const u16,
        ) -> *mut c_void;
        fn MapViewOfFile(
            h_file_mapping_object: *mut c_void,
            dw_desired_access: u32,
            dw_file_offset_high: u32,
            dw_file_offset_low: u32,
            dw_number_of_bytes_to_map: usize,
        ) -> *mut c_void;
        fn UnmapViewOfFile(lp_base_address: *const c_void) -> i32;
        fn CloseHandle(h_object: *mut c_void) -> i32;
    }

    struct MappingHandle(*mut c_void);

    impl Drop for MappingHandle {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    let _ = CloseHandle(self.0);
                }
            }
        }
    }

    struct MappedView(*mut c_void);

    impl Drop for MappedView {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    let _ = UnmapViewOfFile(self.0);
                }
            }
        }
    }

    fn open_and_map(name: &str, access: u32, bytes_to_map: usize) -> Result<(MappingHandle, MappedView)> {
        let wide = validate_shm_name(name)?;
        // CONSTRAINT: Open only pre-existing pagefile-backed mappings created by the host JVM.
        let handle = unsafe { OpenFileMappingW(access, 0, wide.as_ptr()) };
        if handle.is_null() {
            return Err(anyhow!("OpenFileMappingW failed for {name}"));
        }
        let handle_guard = MappingHandle(handle);
        let view = unsafe { MapViewOfFile(handle_guard.0, access, 0, 0, bytes_to_map) };
        if view.is_null() {
            return Err(anyhow!("MapViewOfFile failed for {name} (len={bytes_to_map})"));
        }
        Ok((handle_guard, MappedView(view)))
    }

    pub fn with_shm_bytes<T, F>(name: &str, len: usize, f: F) -> Result<T>
    where
        F: FnOnce(&[u8]) -> T,
    {
        if len == 0 || len > MAX_SHM_INPUT_BYTES {
            return Err(anyhow!("Shared memory input length out of bounds: {len}"));
        }
        let (_handle, view) = open_and_map(name, FILE_MAP_READ, len)?;
        let src = unsafe { slice::from_raw_parts(view.0 as *const u8, len) };
        Ok(f(src))
    }

    pub fn read_shm_bytes(name: &str, len: usize) -> Result<Vec<u8>> {
        with_shm_bytes(name, len, |src| src.to_vec())
    }

    pub fn write_shm_bytes(name: &str, cap: usize, data: &[u8]) -> Result<()> {
        if cap == 0 || cap > MAX_SHM_OUTPUT_BYTES {
            return Err(anyhow!("Shared memory output capacity out of bounds: {cap}"));
        }
        if data.is_empty() || data.len() > cap {
            return Err(anyhow!(
                "Shared memory output payload exceeds capacity: len={} cap={cap}",
                data.len()
            ));
        }
        let (_handle, view) = open_and_map(name, FILE_MAP_WRITE, data.len())?;
        unsafe {
            ptr::copy_nonoverlapping(data.as_ptr(), view.0 as *mut u8, data.len());
        }
        Ok(())
    }
}

#[cfg(not(windows))]
mod imp {
    use super::*;

    pub fn with_shm_bytes<T, F>(_name: &str, _len: usize, _f: F) -> Result<T>
    where
        F: FnOnce(&[u8]) -> T,
    {
        Err(anyhow!("Shared memory IPC is only supported on Windows"))
    }

    pub fn read_shm_bytes(_name: &str, _len: usize) -> Result<Vec<u8>> {
        Err(anyhow!("Shared memory IPC is only supported on Windows"))
    }

    pub fn write_shm_bytes(_name: &str, _cap: usize, _data: &[u8]) -> Result<()> {
        Err(anyhow!("Shared memory IPC is only supported on Windows"))
    }
}

pub use imp::{read_shm_bytes, with_shm_bytes, write_shm_bytes};

#[cfg(all(test, windows))]
mod tests {
    use super::*;
    use std::ffi::c_void;
    use std::ptr;
    use std::sync::atomic::{AtomicU64, Ordering};

    const PAGE_READWRITE: u32 = 0x04;
    const FILE_MAP_ALL_ACCESS: u32 = 0x000F_001F;
    const INVALID_HANDLE_VALUE: *mut c_void = -1isize as *mut c_void;

    static TEST_SEQ: AtomicU64 = AtomicU64::new(1);

    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn CreateFileMappingW(
            h_file: *mut c_void,
            lp_attributes: *mut c_void,
            fl_protect: u32,
            dw_maximum_size_high: u32,
            dw_maximum_size_low: u32,
            lp_name: *const u16,
        ) -> *mut c_void;
        fn MapViewOfFile(
            h_file_mapping_object: *mut c_void,
            dw_desired_access: u32,
            dw_file_offset_high: u32,
            dw_file_offset_low: u32,
            dw_number_of_bytes_to_map: usize,
        ) -> *mut c_void;
        fn UnmapViewOfFile(lp_base_address: *const c_void) -> i32;
        fn CloseHandle(h_object: *mut c_void) -> i32;
    }

    #[test]
    fn validates_namespace_and_roundtrips_pagefile_mapping() {
        assert!(validate_shm_name("").is_err());
        assert!(validate_shm_name("Global\\gamanga_ai_bad").is_err());
        assert!(validate_shm_name("Local\\other_1").is_err());
        assert!(validate_shm_name("Local\\gamanga_ai_bad\0x").is_err());

        let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let name = format!("Local\\gamanga_ai_test_{}_{}", std::process::id(), seq);
        let wide = validate_shm_name(&name).expect("valid name");
        let cap = 4096usize;
        let handle = unsafe {
            CreateFileMappingW(
                INVALID_HANDLE_VALUE,
                ptr::null_mut(),
                PAGE_READWRITE,
                0,
                cap as u32,
                wide.as_ptr(),
            )
        };
        assert!(!handle.is_null());
        let view = unsafe { MapViewOfFile(handle, FILE_MAP_ALL_ACCESS, 0, 0, cap) };
        assert!(!view.is_null());

        let payload = b"gamanga-shm-roundtrip-0123456789";
        unsafe {
            ptr::copy_nonoverlapping(payload.as_ptr(), view as *mut u8, payload.len());
        }
        let read_back = read_shm_bytes(&name, payload.len()).expect("read_shm_bytes");
        assert_eq!(read_back, payload);

        let reply = vec![0xABu8; 256];
        write_shm_bytes(&name, cap, &reply).expect("write_shm_bytes");
        let written = unsafe { std::slice::from_raw_parts(view as *const u8, reply.len()) };
        assert_eq!(written, reply.as_slice());

        assert!(write_shm_bytes(&name, 16, &reply).is_err());
        assert!(read_shm_bytes(&name, 0).is_err());

        unsafe {
            let _ = UnmapViewOfFile(view);
            let _ = CloseHandle(handle);
        }
    }
}
