use serde::Serialize;

pub const MAX_DPAPI_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Serialize)]
pub struct SmbShareItem {
    pub name: String,
    pub unc_path: String,
}

#[derive(Debug, Serialize)]
pub struct SmbSharesResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub shares: Option<Vec<SmbShareItem>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub win32_error: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl SmbSharesResponse {
    pub fn err(msg: String, win32_error: Option<u32>) -> Self {
        Self {
            ok: false,
            shares: None,
            win32_error,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct SmbMappedItem {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_drive: Option<String>,
    pub remote_unc: String,
}

#[derive(Debug, Serialize)]
pub struct SmbMappedResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub entries: Option<Vec<SmbMappedItem>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl SmbMappedResponse {
    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            entries: None,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct SmbConnectResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub win32_error: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl SmbConnectResponse {
    pub fn ok() -> Self {
        Self {
            ok: true,
            win32_error: None,
            error: None,
        }
    }

    pub fn err(msg: String, win32_error: Option<u32>) -> Self {
        Self {
            ok: false,
            win32_error,
            error: Some(msg),
        }
    }
}

#[derive(Debug, Serialize)]
pub struct DpapiResponse {
    pub ok: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub byte_len: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl DpapiResponse {
    pub fn ok(byte_len: usize) -> Self {
        Self {
            ok: true,
            byte_len: Some(byte_len as u64),
            error: None,
        }
    }

    pub fn err(msg: String) -> Self {
        Self {
            ok: false,
            byte_len: None,
            error: Some(msg),
        }
    }
}

#[cfg(windows)]
mod imp {
    use super::*;
    use std::collections::HashSet;
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::Foundation::{
        GetLastError, LocalFree, ERROR_MORE_DATA, ERROR_NO_MORE_ITEMS, HANDLE, HLOCAL, NO_ERROR,
    };
    use windows_sys::Win32::NetworkManagement::NetManagement::{
        NetApiBufferFree, MAX_PREFERRED_LENGTH, NERR_Success,
    };
    use windows_sys::Win32::NetworkManagement::WNet::{
        WNetAddConnection2W, WNetCloseEnum, WNetEnumResourceW, WNetOpenEnumW, NETRESOURCEW,
        RESOURCETYPE_ANY, RESOURCETYPE_DISK, RESOURCE_CONNECTED, RESOURCE_REMEMBERED,
    };
    use windows_sys::Win32::Security::Cryptography::{
        CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };
    use windows_sys::Win32::Storage::FileSystem::{
        NetShareEnum, SHARE_INFO_1, STYPE_DISKTREE, STYPE_MASK,
    };

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(Some(0)).collect()
    }

    unsafe fn wide_ptr_to_string(ptr: *const u16) -> Option<String> {
        if ptr.is_null() {
            return None;
        }
        let mut len = 0usize;
        while *ptr.add(len) != 0 {
            len += 1;
            if len > 32768 {
                break;
            }
        }
        let slice = std::slice::from_raw_parts(ptr, len);
        Some(String::from_utf16_lossy(slice))
    }

    struct NetApiBufGuard(*mut u8);
    impl Drop for NetApiBufGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    NetApiBufferFree(self.0 as *const _);
                }
            }
        }
    }

    struct WNetEnumGuard(HANDLE);
    impl Drop for WNetEnumGuard {
        fn drop(&mut self) {
            if self.0 != 0 {
                unsafe {
                    WNetCloseEnum(self.0);
                }
            }
        }
    }

    struct LocalFreeGuard(*mut u8);
    impl Drop for LocalFreeGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    LocalFree(self.0 as HLOCAL);
                }
            }
        }
    }

    fn zeroize_u16_vec(buf: &mut [u16]) {
        for slot in buf.iter_mut() {
            unsafe {
                std::ptr::write_volatile(slot, 0);
            }
        }
        std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
    }

    pub fn smb_list_shares(host: &str) -> SmbSharesResponse {
        let clean = host.trim().trim_matches('\\').trim_matches('/');
        if clean.is_empty() || clean.contains('\\') || clean.contains('/') {
            return SmbSharesResponse::err("Invalid SMB host".to_string(), None);
        }
        let server_name = format!("\\\\{}", clean);
        let server_wide = to_wide_null(&server_name);

        let mut shares = Vec::new();
        let mut seen_lower = HashSet::new();
        let mut resume_handle: u32 = 0;

        for _ in 0..256 {
            let mut buf: *mut u8 = null_mut();
            let mut entries_read: u32 = 0;
            let mut total_entries: u32 = 0;
            let status = unsafe {
                NetShareEnum(
                    server_wide.as_ptr(),
                    1,
                    &mut buf,
                    MAX_PREFERRED_LENGTH,
                    &mut entries_read,
                    &mut total_entries,
                    &mut resume_handle,
                )
            };
            let _guard = NetApiBufGuard(buf);

            if status != NERR_Success && status != ERROR_MORE_DATA {
                return SmbSharesResponse::err(
                    format!("NetShareEnum failed with Win32 error {}", status),
                    Some(status),
                );
            }
            if !buf.is_null() && entries_read > 0 {
                let items =
                    unsafe { std::slice::from_raw_parts(buf as *const SHARE_INFO_1, entries_read as usize) };
                for item in items {
                    let base_type = item.shi1_type & STYPE_MASK;
                    if base_type != STYPE_DISKTREE {
                        continue;
                    }
                    let Some(name) = (unsafe { wide_ptr_to_string(item.shi1_netname) }) else {
                        continue;
                    };
                    let trimmed = name.trim();
                    if trimmed.is_empty() || trimmed.ends_with('$') {
                        continue;
                    }
                    let key = trimmed.to_lowercase();
                    if seen_lower.insert(key) {
                        shares.push(SmbShareItem {
                            name: trimmed.to_string(),
                            unc_path: format!("\\\\{}\\{}", clean, trimmed),
                        });
                    }
                }
            }
            if status != ERROR_MORE_DATA {
                break;
            }
        }

        SmbSharesResponse {
            ok: true,
            shares: Some(shares),
            win32_error: None,
            error: None,
        }
    }

    pub fn smb_connect_share(
        remote_unc: &str,
        username: Option<&str>,
        password: Option<&str>,
    ) -> SmbConnectResponse {
        let trimmed_remote = remote_unc.trim().trim_end_matches('\\');
        if trimmed_remote.is_empty() {
            return SmbConnectResponse::err("Empty SMB remote UNC".to_string(), None);
        }
        let mut remote_wide = to_wide_null(trimmed_remote);
        let mut user_wide = username
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(to_wide_null);
        // CONSTRAINT: Password buffer is zeroized immediately after WNetAddConnection2W
        // and never included in any error or diagnostic message.
        let mut pass_wide = password.map(to_wide_null);

        // CONSTRAINT: Use RESOURCETYPE_ANY so both disk shares and \\host\IPC$ succeed
        // without triggering ERROR_BAD_DEV_TYPE (66).
        let nr = NETRESOURCEW {
            dwScope: 0,
            dwType: RESOURCETYPE_ANY,
            dwDisplayType: 0,
            dwUsage: 0,
            lpLocalName: null_mut(),
            lpRemoteName: remote_wide.as_mut_ptr(),
            lpComment: null_mut(),
            lpProvider: null_mut(),
        };

        let user_ptr = user_wide
            .as_ref()
            .map(|v| v.as_ptr())
            .unwrap_or(null());
        let pass_ptr = pass_wide
            .as_ref()
            .map(|v| v.as_ptr())
            .unwrap_or(null());

        let code = unsafe { WNetAddConnection2W(&nr, pass_ptr, user_ptr, 0) };

        if let Some(ref mut pw) = pass_wide {
            zeroize_u16_vec(pw);
        }
        if let Some(ref mut uw) = user_wide {
            zeroize_u16_vec(uw);
        }

        if code == NO_ERROR {
            SmbConnectResponse::ok()
        } else {
            SmbConnectResponse::err(
                format!("WNetAddConnection2W failed with Win32 error {}", code),
                Some(code),
            )
        }
    }

    fn collect_wnet_scope(
        scope: u32,
        out: &mut Vec<SmbMappedItem>,
        seen: &mut HashSet<String>,
    ) -> Result<(), u32> {
        let mut handle: HANDLE = 0;
        let open_code =
            unsafe { WNetOpenEnumW(scope, RESOURCETYPE_DISK, 0, null_mut(), &mut handle) };
        if open_code != NO_ERROR || handle == 0 {
            return Err(open_code);
        }
        let _guard = WNetEnumGuard(handle);

        // 8-byte aligned backing storage for NETRESOURCEW structs returned by WNetEnumResourceW.
        let mut raw_buf = vec![0u64; 2048];
        for _ in 0..256 {
            let mut count: u32 = u32::MAX;
            let mut buf_size: u32 = (raw_buf.len() * std::mem::size_of::<u64>()) as u32;
            let enum_code = unsafe {
                WNetEnumResourceW(
                    handle,
                    &mut count,
                    raw_buf.as_mut_ptr() as *mut _,
                    &mut buf_size,
                )
            };
            if enum_code == ERROR_NO_MORE_ITEMS {
                break;
            }
            let current_bytes = raw_buf.len() * std::mem::size_of::<u64>();
            if enum_code == ERROR_MORE_DATA && (buf_size as usize) > current_bytes {
                if (buf_size as usize) > 4 * 1024 * 1024 {
                    break;
                }
                let needed_words = (buf_size as usize).div_ceil(std::mem::size_of::<u64>());
                raw_buf.resize(needed_words, 0);
                continue;
            }
            if enum_code != NO_ERROR {
                break;
            }
            if count == 0 {
                break;
            }
            let max_items = current_bytes / std::mem::size_of::<NETRESOURCEW>();
            let safe_count = (count as usize).min(max_items);
            if safe_count == 0 {
                break;
            }
            let items = unsafe {
                std::slice::from_raw_parts(
                    raw_buf.as_ptr() as *const NETRESOURCEW,
                    safe_count,
                )
            };
            for item in items {
                let Some(remote_raw) = (unsafe { wide_ptr_to_string(item.lpRemoteName) }) else {
                    continue;
                };
                let remote = remote_raw.trim().trim_end_matches('\\').to_string();
                if !remote.starts_with("\\\\") {
                    continue;
                }
                if remote.to_ascii_lowercase().ends_with("\\ipc$") {
                    continue;
                }
                let local_drive = unsafe { wide_ptr_to_string(item.lpLocalName) }
                    .map(|s| s.trim().to_ascii_uppercase())
                    .filter(|s| !s.is_empty());
                let dedup_key = format!(
                    "{}|{}",
                    local_drive.as_deref().unwrap_or(""),
                    remote.to_lowercase()
                );
                if seen.insert(dedup_key) {
                    out.push(SmbMappedItem {
                        local_drive,
                        remote_unc: remote,
                    });
                }
            }
        }
        Ok(())
    }

    pub fn smb_list_mapped() -> SmbMappedResponse {
        let mut entries = Vec::new();
        let mut seen = HashSet::new();
        let r1 = collect_wnet_scope(RESOURCE_CONNECTED, &mut entries, &mut seen);
        let r2 = collect_wnet_scope(RESOURCE_REMEMBERED, &mut entries, &mut seen);
        if r1.is_err() && r2.is_err() {
            return SmbMappedResponse::err(format!(
                "WNetOpenEnumW failed (connected={:?}, remembered={:?})",
                r1.err(),
                r2.err()
            ));
        }
        SmbMappedResponse {
            ok: true,
            entries: Some(entries),
            error: None,
        }
    }

    pub fn dpapi_protect(plain: &[u8]) -> (DpapiResponse, Option<Vec<u8>>) {
        if plain.len() > MAX_DPAPI_BYTES {
            return (
                DpapiResponse::err(format!("DPAPI input exceeds {} bytes", MAX_DPAPI_BYTES)),
                None,
            );
        }
        // CONSTRAINT: Win32 CryptProtectData rejects pbData == NULL even when cbData == 0
        // (ERROR_INVALID_PARAMETER); pass a valid non-null pointer for empty slices.
        let mut empty_sentinel: u8 = 0;
        let in_blob = CRYPT_INTEGER_BLOB {
            cbData: plain.len() as u32,
            pbData: if plain.is_empty() {
                &mut empty_sentinel as *mut u8
            } else {
                plain.as_ptr() as *mut u8
            },
        };
        let mut out_blob = CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: null_mut(),
        };
        let ok = unsafe {
            CryptProtectData(
                &in_blob,
                null(),
                null(),
                null_mut(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        let _guard = LocalFreeGuard(out_blob.pbData);
        if ok == 0 {
            let code = unsafe { GetLastError() };
            return (
                DpapiResponse::err(format!("CryptProtectData failed with Win32 error {}", code)),
                None,
            );
        }
        let bytes = if out_blob.cbData == 0 || out_blob.pbData.is_null() {
            Vec::new()
        } else {
            unsafe { std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize) }.to_vec()
        };
        (DpapiResponse::ok(bytes.len()), Some(bytes))
    }

    pub fn dpapi_unprotect(cipher: &[u8]) -> (DpapiResponse, Option<Vec<u8>>) {
        if cipher.is_empty() || cipher.len() > MAX_DPAPI_BYTES {
            return (
                DpapiResponse::err("Invalid DPAPI ciphertext length".to_string()),
                None,
            );
        }
        let in_blob = CRYPT_INTEGER_BLOB {
            cbData: cipher.len() as u32,
            pbData: cipher.as_ptr() as *mut u8,
        };
        let mut out_blob = CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: null_mut(),
        };
        let ok = unsafe {
            CryptUnprotectData(
                &in_blob,
                null_mut(),
                null(),
                null_mut(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        let _guard = LocalFreeGuard(out_blob.pbData);
        if ok == 0 {
            let code = unsafe { GetLastError() };
            return (
                DpapiResponse::err(format!(
                    "CryptUnprotectData failed with Win32 error {}",
                    code
                )),
                None,
            );
        }
        let bytes = if out_blob.cbData == 0 || out_blob.pbData.is_null() {
            Vec::new()
        } else {
            let slice =
                unsafe { std::slice::from_raw_parts_mut(out_blob.pbData, out_blob.cbData as usize) };
            let copied = slice.to_vec();
            for b in slice.iter_mut() {
                unsafe { std::ptr::write_volatile(b, 0) };
            }
            std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
            copied
        };
        (DpapiResponse::ok(bytes.len()), Some(bytes))
    }
}

#[cfg(not(windows))]
mod imp {
    use super::*;

    pub fn smb_list_shares(_host: &str) -> SmbSharesResponse {
        SmbSharesResponse::err("Win32 SMB API is only supported on Windows".to_string(), None)
    }

    pub fn smb_connect_share(
        _remote_unc: &str,
        _username: Option<&str>,
        _password: Option<&str>,
    ) -> SmbConnectResponse {
        SmbConnectResponse::err("Win32 SMB API is only supported on Windows".to_string(), None)
    }

    pub fn smb_list_mapped() -> SmbMappedResponse {
        SmbMappedResponse::err("Win32 SMB API is only supported on Windows".to_string())
    }

    pub fn dpapi_protect(_plain: &[u8]) -> (DpapiResponse, Option<Vec<u8>>) {
        (
            DpapiResponse::err("Win32 DPAPI is only supported on Windows".to_string()),
            None,
        )
    }

    pub fn dpapi_unprotect(_cipher: &[u8]) -> (DpapiResponse, Option<Vec<u8>>) {
        (
            DpapiResponse::err("Win32 DPAPI is only supported on Windows".to_string()),
            None,
        )
    }
}

pub use imp::{dpapi_protect, dpapi_unprotect, smb_connect_share, smb_list_mapped, smb_list_shares};

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    #[test]
    fn dpapi_protect_and_unprotect_roundtrip() {
        let secret = b"gamanga-secret-token-2026-test";
        let (p_resp, cipher) = dpapi_protect(secret);
        assert!(p_resp.ok);
        let cipher_bytes = cipher.expect("ciphertext present");
        assert!(!cipher_bytes.is_empty());
        assert_ne!(cipher_bytes.as_slice(), secret);

        let (u_resp, plain) = dpapi_unprotect(&cipher_bytes);
        assert!(u_resp.ok);
        assert_eq!(plain.expect("plaintext present").as_slice(), secret);
    }

    #[test]
    fn dpapi_empty_slice_roundtrip() {
        let (p_resp, cipher) = dpapi_protect(&[]);
        assert!(p_resp.ok);
        let cipher_bytes = cipher.expect("ciphertext present");
        assert!(!cipher_bytes.is_empty());

        let (u_resp, plain) = dpapi_unprotect(&cipher_bytes);
        assert!(u_resp.ok);
        assert!(plain.expect("empty plaintext").is_empty());
    }

    #[test]
    fn smb_list_mapped_succeeds_without_panic() {
        let resp = smb_list_mapped();
        assert!(resp.ok);
        assert!(resp.entries.is_some());
    }
}
