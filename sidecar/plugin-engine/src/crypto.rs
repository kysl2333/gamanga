use aes::{Aes128, Aes192, Aes256};
use base64::engine::general_purpose::{STANDARD as BASE64_STD, URL_SAFE_NO_PAD as BASE64_URL};
use base64::Engine;
use cipher::block_padding::{NoPadding, Pkcs7};
use cipher::{BlockDecryptMut, BlockEncrypt, BlockEncryptMut, KeyInit, KeyIvInit};
use encoding_rs::GBK;
use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;
use hmac::{Hmac, Mac};
use md5::{Digest as Md5Digest, Md5};
use sha1::Sha1;
use sha2::{Sha256, Sha512};
use std::borrow::Cow;
use std::io::{Read, Write};

// CONSTRAINT: Cap decompressed gzip output to prevent decompression bombs from untrusted scripts.
const MAX_GZIP_OUTPUT_BYTES: usize = 32 * 1024 * 1024;

type Aes128CbcDec = cbc::Decryptor<Aes128>;
type Aes192CbcDec = cbc::Decryptor<Aes192>;
type Aes256CbcDec = cbc::Decryptor<Aes256>;

type Aes128CbcEnc = cbc::Encryptor<Aes128>;
type Aes192CbcEnc = cbc::Encryptor<Aes192>;
type Aes256CbcEnc = cbc::Encryptor<Aes256>;

type Aes128EcbDec = ecb::Decryptor<Aes128>;
type Aes192EcbDec = ecb::Decryptor<Aes192>;
type Aes256EcbDec = ecb::Decryptor<Aes256>;

type Aes128EcbEnc = ecb::Encryptor<Aes128>;
type Aes192EcbEnc = ecb::Encryptor<Aes192>;
type Aes256EcbEnc = ecb::Encryptor<Aes256>;

pub fn hash_bytes(algo: &str, data: &[u8]) -> Result<Vec<u8>, String> {
    match algo.to_ascii_lowercase().as_str() {
        "md5" => Ok(Md5::digest(data).to_vec()),
        "sha1" | "sha-1" => Ok(Sha1::digest(data).to_vec()),
        "sha256" | "sha-256" => Ok(Sha256::digest(data).to_vec()),
        "sha512" | "sha-512" => Ok(Sha512::digest(data).to_vec()),
        other => Err(format!("Unsupported hash algorithm: {}", other)),
    }
}

pub fn hmac_bytes(algo: &str, key: &[u8], data: &[u8]) -> Result<Vec<u8>, String> {
    match algo.to_ascii_lowercase().as_str() {
        "md5" => {
            let mut mac = <Hmac<Md5> as Mac>::new_from_slice(key)
                .map_err(|e| format!("Invalid HMAC key: {}", e))?;
            mac.update(data);
            Ok(mac.finalize().into_bytes().to_vec())
        }
        "sha1" | "sha-1" => {
            let mut mac = <Hmac<Sha1> as Mac>::new_from_slice(key)
                .map_err(|e| format!("Invalid HMAC key: {}", e))?;
            mac.update(data);
            Ok(mac.finalize().into_bytes().to_vec())
        }
        "sha256" | "sha-256" => {
            let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key)
                .map_err(|e| format!("Invalid HMAC key: {}", e))?;
            mac.update(data);
            Ok(mac.finalize().into_bytes().to_vec())
        }
        "sha512" | "sha-512" => {
            let mut mac = <Hmac<Sha512> as Mac>::new_from_slice(key)
                .map_err(|e| format!("Invalid HMAC key: {}", e))?;
            mac.update(data);
            Ok(mac.finalize().into_bytes().to_vec())
        }
        other => Err(format!("Unsupported HMAC algorithm: {}", other)),
    }
}

pub fn base64_encode(data: &[u8]) -> String {
    BASE64_STD.encode(data)
}

fn strip_whitespace_cow(input: &str) -> Cow<'_, str> {
    if input.chars().any(char::is_whitespace) {
        Cow::Owned(input.chars().filter(|c| !c.is_whitespace()).collect())
    } else {
        Cow::Borrowed(input)
    }
}

pub fn base64_decode(input: &str) -> Result<Vec<u8>, String> {
    let cleaned = strip_whitespace_cow(input);
    if let Ok(bytes) = BASE64_STD.decode(cleaned.as_ref()) {
        return Ok(bytes);
    }
    let trimmed = cleaned.as_ref().trim_end_matches('=');
    BASE64_URL
        .decode(trimmed)
        .map_err(|e| format!("Invalid base64 input: {}", e))
}

pub fn hex_encode(data: &[u8]) -> String {
    hex::encode(data)
}

pub fn hex_decode(input: &str) -> Result<Vec<u8>, String> {
    let cleaned = strip_whitespace_cow(input);
    hex::decode(cleaned.as_ref()).map_err(|e| format!("Invalid hex input: {}", e))
}

pub fn aes_cbc_decrypt_with_padding(
    ciphertext: &[u8],
    key: &[u8],
    iv: &[u8],
    pkcs7_padding: bool,
) -> Result<Vec<u8>, String> {
    if iv.len() != 16 {
        return Err(format!("AES-CBC requires 16-byte IV, got {}", iv.len()));
    }
    let mut buf = ciphertext.to_vec();
    let plain_len = if pkcs7_padding {
        match key.len() {
            16 => Aes128CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-128-CBC init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-128-CBC decrypt failed: {}", e))?
                .len(),
            24 => Aes192CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-192-CBC init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-192-CBC decrypt failed: {}", e))?
                .len(),
            32 => Aes256CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-256-CBC init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-256-CBC decrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    } else {
        match key.len() {
            16 => Aes128CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-128-CBC init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-128-CBC decrypt failed: {}", e))?
                .len(),
            24 => Aes192CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-192-CBC init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-192-CBC decrypt failed: {}", e))?
                .len(),
            32 => Aes256CbcDec::new_from_slices(key, iv)
                .map_err(|e| format!("AES-256-CBC init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-256-CBC decrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    };
    buf.truncate(plain_len);
    Ok(buf)
}

pub fn aes_cbc_encrypt_with_padding(
    plaintext: &[u8],
    key: &[u8],
    iv: &[u8],
    pkcs7_padding: bool,
) -> Result<Vec<u8>, String> {
    if iv.len() != 16 {
        return Err(format!("AES-CBC requires 16-byte IV, got {}", iv.len()));
    }
    let mut buf = if pkcs7_padding {
        let mut b = vec![0u8; plaintext.len() + 16];
        b[..plaintext.len()].copy_from_slice(plaintext);
        b
    } else {
        plaintext.to_vec()
    };
    let ct_len = if pkcs7_padding {
        match key.len() {
            16 => Aes128CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-128-CBC init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-128-CBC encrypt failed: {}", e))?
                .len(),
            24 => Aes192CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-192-CBC init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-192-CBC encrypt failed: {}", e))?
                .len(),
            32 => Aes256CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-256-CBC init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-256-CBC encrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    } else {
        match key.len() {
            16 => Aes128CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-128-CBC init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-128-CBC encrypt failed: {}", e))?
                .len(),
            24 => Aes192CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-192-CBC init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-192-CBC encrypt failed: {}", e))?
                .len(),
            32 => Aes256CbcEnc::new_from_slices(key, iv)
                .map_err(|e| format!("AES-256-CBC init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-256-CBC encrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    };
    buf.truncate(ct_len);
    Ok(buf)
}

pub fn aes_ecb_decrypt_with_padding(
    ciphertext: &[u8],
    key: &[u8],
    pkcs7_padding: bool,
) -> Result<Vec<u8>, String> {
    let mut buf = ciphertext.to_vec();
    let plain_len = if pkcs7_padding {
        match key.len() {
            16 => Aes128EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-128-ECB init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-128-ECB decrypt failed: {}", e))?
                .len(),
            24 => Aes192EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-192-ECB init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-192-ECB decrypt failed: {}", e))?
                .len(),
            32 => Aes256EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-256-ECB init failed: {}", e))?
                .decrypt_padded_mut::<Pkcs7>(&mut buf)
                .map_err(|e| format!("AES-256-ECB decrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    } else {
        match key.len() {
            16 => Aes128EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-128-ECB init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-128-ECB decrypt failed: {}", e))?
                .len(),
            24 => Aes192EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-192-ECB init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-192-ECB decrypt failed: {}", e))?
                .len(),
            32 => Aes256EcbDec::new_from_slice(key)
                .map_err(|e| format!("AES-256-ECB init failed: {}", e))?
                .decrypt_padded_mut::<NoPadding>(&mut buf)
                .map_err(|e| format!("AES-256-ECB decrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    };
    buf.truncate(plain_len);
    Ok(buf)
}

pub fn aes_ecb_encrypt_with_padding(
    plaintext: &[u8],
    key: &[u8],
    pkcs7_padding: bool,
) -> Result<Vec<u8>, String> {
    let mut buf = if pkcs7_padding {
        let mut b = vec![0u8; plaintext.len() + 16];
        b[..plaintext.len()].copy_from_slice(plaintext);
        b
    } else {
        plaintext.to_vec()
    };
    let ct_len = if pkcs7_padding {
        match key.len() {
            16 => Aes128EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-128-ECB init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-128-ECB encrypt failed: {}", e))?
                .len(),
            24 => Aes192EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-192-ECB init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-192-ECB encrypt failed: {}", e))?
                .len(),
            32 => Aes256EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-256-ECB init failed: {}", e))?
                .encrypt_padded_mut::<Pkcs7>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-256-ECB encrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    } else {
        match key.len() {
            16 => Aes128EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-128-ECB init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-128-ECB encrypt failed: {}", e))?
                .len(),
            24 => Aes192EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-192-ECB init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-192-ECB encrypt failed: {}", e))?
                .len(),
            32 => Aes256EcbEnc::new_from_slice(key)
                .map_err(|e| format!("AES-256-ECB init failed: {}", e))?
                .encrypt_padded_mut::<NoPadding>(&mut buf, plaintext.len())
                .map_err(|e| format!("AES-256-ECB encrypt failed: {}", e))?
                .len(),
            n => return Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    };
    buf.truncate(ct_len);
    Ok(buf)
}

pub fn gzip_compress(data: &[u8]) -> Result<Vec<u8>, String> {
    let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
    encoder
        .write_all(data)
        .map_err(|e| format!("Gzip compress failed: {}", e))?;
    encoder
        .finish()
        .map_err(|e| format!("Gzip finish failed: {}", e))
}

pub fn gzip_decompress_interruptible(
    data: &[u8],
    should_interrupt: &dyn Fn() -> bool,
) -> Result<Vec<u8>, String> {
    let mut decoder = GzDecoder::new(data);
    let mut out = Vec::new();
    let mut chunk = vec![0u8; 64 * 1024];
    loop {
        if should_interrupt() {
            return Err("Gzip decompress interrupted".to_string());
        }
        let n = decoder
            .read(&mut chunk)
            .map_err(|e| format!("Gzip decompress failed: {}", e))?;
        if n == 0 {
            break;
        }
        if out.len().saturating_add(n) > MAX_GZIP_OUTPUT_BYTES {
            return Err(format!(
                "Gzip output exceeds safety limit ({} bytes)",
                MAX_GZIP_OUTPUT_BYTES
            ));
        }
        out.extend_from_slice(&chunk[..n]);
    }
    Ok(out)
}

pub fn gbk_encode(input: &str) -> Vec<u8> {
    let (cow, _, _) = GBK.encode(input);
    cow.into_owned()
}

pub fn gbk_decode(data: &[u8]) -> String {
    let (cow, _, _) = GBK.decode(data);
    cow.into_owned()
}

enum AesBlockCipher {
    A128(Aes128),
    A192(Aes192),
    A256(Aes256),
}

impl AesBlockCipher {
    fn new(key: &[u8]) -> Result<Self, String> {
        match key.len() {
            16 => Aes128::new_from_slice(key)
                .map(Self::A128)
                .map_err(|e| format!("AES-128 init failed: {}", e)),
            24 => Aes192::new_from_slice(key)
                .map(Self::A192)
                .map_err(|e| format!("AES-192 init failed: {}", e)),
            32 => Aes256::new_from_slice(key)
                .map(Self::A256)
                .map_err(|e| format!("AES-256 init failed: {}", e)),
            n => Err(format!("AES key must be 16/24/32 bytes, got {}", n)),
        }
    }

    fn encrypt_block(&self, block: &mut [u8; 16]) {
        let generic = cipher::generic_array::GenericArray::from_mut_slice(block);
        match self {
            Self::A128(c) => c.encrypt_block(generic),
            Self::A192(c) => c.encrypt_block(generic),
            Self::A256(c) => c.encrypt_block(generic),
        }
    }
}

/// NIST SP 800-38A AES-CFB-128 encryption (full-block feedback, no padding).
pub fn aes_cfb_encrypt(plaintext: &[u8], key: &[u8], iv: &[u8]) -> Result<Vec<u8>, String> {
    if iv.len() != 16 {
        return Err(format!("AES-CFB requires 16-byte IV, got {}", iv.len()));
    }
    let cipher = AesBlockCipher::new(key)?;
    let mut feedback = [0u8; 16];
    feedback.copy_from_slice(iv);
    let mut out = Vec::with_capacity(plaintext.len());
    for chunk in plaintext.chunks(16) {
        let mut ks = feedback;
        cipher.encrypt_block(&mut ks);
        let mut next_fb = [0u8; 16];
        for (i, &b) in chunk.iter().enumerate() {
            let c = b ^ ks[i];
            out.push(c);
            next_fb[i] = c;
        }
        feedback = next_fb;
    }
    Ok(out)
}

/// NIST SP 800-38A AES-CFB-128 decryption (full-block feedback, no padding).
pub fn aes_cfb_decrypt(ciphertext: &[u8], key: &[u8], iv: &[u8]) -> Result<Vec<u8>, String> {
    if iv.len() != 16 {
        return Err(format!("AES-CFB requires 16-byte IV, got {}", iv.len()));
    }
    let cipher = AesBlockCipher::new(key)?;
    let mut feedback = [0u8; 16];
    feedback.copy_from_slice(iv);
    let mut out = Vec::with_capacity(ciphertext.len());
    for chunk in ciphertext.chunks(16) {
        let mut ks = feedback;
        cipher.encrypt_block(&mut ks);
        let mut next_fb = [0u8; 16];
        for (i, &c) in chunk.iter().enumerate() {
            out.push(c ^ ks[i]);
            next_fb[i] = c;
        }
        feedback = next_fb;
    }
    Ok(out)
}

/// NIST SP 800-38A AES-OFB-128 stream cipher (encryption and decryption are identical).
pub fn aes_ofb_crypt(data: &[u8], key: &[u8], iv: &[u8]) -> Result<Vec<u8>, String> {
    if iv.len() != 16 {
        return Err(format!("AES-OFB requires 16-byte IV, got {}", iv.len()));
    }
    let cipher = AesBlockCipher::new(key)?;
    let mut feedback = [0u8; 16];
    feedback.copy_from_slice(iv);
    let mut out = Vec::with_capacity(data.len());
    for chunk in data.chunks(16) {
        cipher.encrypt_block(&mut feedback);
        for (i, &b) in chunk.iter().enumerate() {
            out.push(b ^ feedback[i]);
        }
    }
    Ok(out)
}

// CONSTRAINT: Cap RSA modulus at 4096 bits so untrusted scripts cannot trigger unbounded CPU work.
const MIN_RSA_MODULUS_BYTES: usize = 64;
const MAX_RSA_MODULUS_BYTES: usize = 512;
const RSA_ENCRYPTION_OID: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01];

struct DerReader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> DerReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    fn read_tlv(&mut self, expected_tag: u8) -> Result<&'a [u8], String> {
        if self.pos >= self.data.len() {
            return Err("Unexpected end of DER input".to_string());
        }
        let tag = self.data[self.pos];
        if tag != expected_tag {
            return Err(format!(
                "Unexpected DER tag 0x{:02x}, expected 0x{:02x}",
                tag, expected_tag
            ));
        }
        self.pos += 1;
        if self.pos >= self.data.len() {
            return Err("Truncated DER length".to_string());
        }
        let first = self.data[self.pos];
        self.pos += 1;
        let len: usize = if first & 0x80 == 0 {
            first as usize
        } else {
            let count = (first & 0x7f) as usize;
            if count == 0
                || count > 4
                || self.pos.checked_add(count).is_none_or(|end| end > self.data.len())
            {
                return Err("Invalid DER length encoding".to_string());
            }
            let mut v: usize = 0;
            for &b in &self.data[self.pos..self.pos + count] {
                v = (v << 8) | (b as usize);
            }
            self.pos += count;
            v
        };
        if self.pos.checked_add(len).is_none_or(|end| end > self.data.len()) {
            return Err("DER element exceeds input bounds".to_string());
        }
        let slice = &self.data[self.pos..self.pos + len];
        self.pos += len;
        Ok(slice)
    }

    fn read_uint_be(&mut self) -> Result<&'a [u8], String> {
        let raw = self.read_tlv(0x02)?;
        if raw.is_empty() {
            return Err("Empty DER integer".to_string());
        }
        if raw[0] & 0x80 != 0 {
            return Err("Negative DER integer in RSA key".to_string());
        }
        let mut start = 0;
        while start + 1 < raw.len() && raw[start] == 0 {
            start += 1;
        }
        Ok(&raw[start..])
    }

    fn has_more(&self) -> bool {
        self.pos < self.data.len()
    }
}

type RsaCrt<'a> = (&'a [u8], &'a [u8], &'a [u8], &'a [u8], &'a [u8]);

struct RsaPrivateKey<'a> {
    n: &'a [u8],
    d: &'a [u8],
    crt: Option<RsaCrt<'a>>,
}

const MAX_RSA_KEY_INPUT_BYTES: usize = 32 * 1024;

fn decode_rsa_key_der(key_bytes: &[u8]) -> Result<Vec<u8>, String> {
    if key_bytes.is_empty() {
        return Err("RSA private key is empty".to_string());
    }
    if key_bytes.len() > MAX_RSA_KEY_INPUT_BYTES {
        return Err("RSA private key exceeds maximum supported size".to_string());
    }
    if key_bytes[0] == 0x30 {
        return Ok(key_bytes.to_vec());
    }
    let text = std::str::from_utf8(key_bytes)
        .map_err(|_| "RSA private key must be DER bytes, PEM text, or Base64 DER".to_string())?;
    let trimmed = text.trim();
    if trimmed.contains("-----BEGIN ") {
        let mut b64 = String::with_capacity(trimmed.len());
        let mut inside = false;
        let mut closed = false;
        for line in trimmed.lines() {
            let l = line.trim();
            if l.starts_with("-----BEGIN ") {
                inside = true;
                continue;
            }
            if l.starts_with("-----END ") {
                if inside {
                    closed = true;
                }
                break;
            }
            if inside {
                b64.push_str(l);
            }
        }
        if !closed || b64.is_empty() {
            return Err("Invalid PEM RSA private key".to_string());
        }
        return base64_decode(&b64);
    }
    base64_decode(trimmed)
}

fn parse_pkcs1_private_key(der: &[u8]) -> Result<RsaPrivateKey<'_>, String> {
    let mut outer = DerReader::new(der);
    let seq = outer.read_tlv(0x30)?;
    if outer.has_more() {
        return Err("Trailing bytes in PKCS#1 RSA private key".to_string());
    }
    let mut r = DerReader::new(seq);
    let _version = r.read_uint_be()?;
    let n = r.read_uint_be()?;
    let _e = r.read_uint_be()?;
    let d = r.read_uint_be()?;
    if n.len() < MIN_RSA_MODULUS_BYTES || n.len() > MAX_RSA_MODULUS_BYTES {
        return Err(format!(
            "Unsupported RSA modulus size: {} bytes (expected {}..={})",
            n.len(),
            MIN_RSA_MODULUS_BYTES,
            MAX_RSA_MODULUS_BYTES
        ));
    }
    if n[n.len() - 1] & 1 == 0 {
        return Err("RSA modulus must be odd".to_string());
    }
    if d.is_empty() || d.len() > n.len() {
        return Err("Invalid RSA private exponent length".to_string());
    }
    let crt = if r.has_more() {
        let p = r.read_uint_be().ok();
        let q = r.read_uint_be().ok();
        let dp = r.read_uint_be().ok();
        let dq = r.read_uint_be().ok();
        let qinv = r.read_uint_be().ok();
        match (p, q, dp, dq, qinv) {
            (Some(p), Some(q), Some(dp), Some(dq), Some(qinv))
                if !p.is_empty()
                    && !q.is_empty()
                    && (p.len() > 1 || p[0] > 1)
                    && (q.len() > 1 || q[0] > 1)
                    && p.len() <= n.len()
                    && q.len() <= n.len()
                    && dp.len() <= p.len()
                    && dq.len() <= q.len()
                    && qinv.len() <= p.len()
                    && (p[p.len() - 1] & 1 == 1)
                    && (q[q.len() - 1] & 1 == 1) =>
            {
                Some((p, q, dp, dq, qinv))
            }
            _ => None,
        }
    } else {
        None
    };
    Ok(RsaPrivateKey { n, d, crt })
}

fn parse_rsa_private_key(der: &[u8]) -> Result<RsaPrivateKey<'_>, String> {
    let mut outer = DerReader::new(der);
    let seq = outer.read_tlv(0x30)?;
    if outer.has_more() {
        return Err("Trailing bytes in RSA private key DER".to_string());
    }
    let mut r = DerReader::new(seq);
    let _version = r.read_uint_be()?;
    if r.pos < r.data.len() && r.data[r.pos] == 0x30 {
        // PKCS#8 PrivateKeyInfo: version, AlgorithmIdentifier(SEQUENCE), privateKey(OCTET STRING)
        let alg_seq = r.read_tlv(0x30)?;
        let mut alg_r = DerReader::new(alg_seq);
        let oid = alg_r.read_tlv(0x06)?;
        if oid != RSA_ENCRYPTION_OID {
            return Err("PKCS#8 key is not rsaEncryption".to_string());
        }
        let pkcs1_der = r.read_tlv(0x04)?;
        return parse_pkcs1_private_key(pkcs1_der);
    }
    parse_pkcs1_private_key(der)
}

fn limbs_from_be(bytes: &[u8]) -> Vec<u32> {
    let len = bytes.len().div_ceil(4).max(1);
    let mut out = vec![0u32; len];
    for (idx, &b) in bytes.iter().rev().enumerate() {
        out[idx / 4] |= (b as u32) << ((idx % 4) * 8);
    }
    while out.len() > 1 && *out.last().unwrap_or(&0) == 0 {
        out.pop();
    }
    out
}

fn limbs_to_be_padded(limbs: &[u32], out_len: usize) -> Vec<u8> {
    let mut out = vec![0u8; out_len];
    for (i, &w) in limbs.iter().enumerate() {
        for b in 0..4 {
            let pos = i * 4 + b;
            if pos < out_len {
                out[out_len - 1 - pos] = ((w >> (b * 8)) & 0xff) as u8;
            }
        }
    }
    out
}

fn limbs_cmp(a: &[u32], b: &[u32]) -> std::cmp::Ordering {
    let mut al = a.len();
    while al > 0 && a[al - 1] == 0 {
        al -= 1;
    }
    let mut bl = b.len();
    while bl > 0 && b[bl - 1] == 0 {
        bl -= 1;
    }
    al.cmp(&bl).then_with(|| {
        for i in (0..al).rev() {
            match a[i].cmp(&b[i]) {
                std::cmp::Ordering::Equal => continue,
                ord => return ord,
            }
        }
        std::cmp::Ordering::Equal
    })
}

fn limbs_sub_in_place(a: &mut [u32], b: &[u32]) {
    let mut borrow: i64 = 0;
    for i in 0..a.len() {
        let bv = if i < b.len() { b[i] as i64 } else { 0 };
        let diff = (a[i] as i64) - bv - borrow;
        if diff < 0 {
            a[i] = (diff + (1i64 << 32)) as u32;
            borrow = 1;
        } else {
            a[i] = diff as u32;
            borrow = 0;
        }
    }
}

fn limbs_add_full(a: &[u32], b: &[u32]) -> Vec<u32> {
    let n = a.len().max(b.len());
    let mut out = Vec::with_capacity(n + 1);
    let mut carry: u64 = 0;
    for i in 0..n {
        let av = if i < a.len() { a[i] as u64 } else { 0 };
        let bv = if i < b.len() { b[i] as u64 } else { 0 };
        let s = av + bv + carry;
        out.push(s as u32);
        carry = s >> 32;
    }
    if carry != 0 {
        out.push(carry as u32);
    }
    out
}

fn limbs_mul_full(a: &[u32], b: &[u32]) -> Vec<u32> {
    let mut out = vec![0u32; a.len() + b.len()];
    for i in 0..a.len() {
        let mut carry: u64 = 0;
        let ai = a[i] as u64;
        for j in 0..b.len() {
            let s = (out[i + j] as u64) + ai * (b[j] as u64) + carry;
            out[i + j] = s as u32;
            carry = s >> 32;
        }
        out[i + b.len()] = carry as u32;
    }
    while out.len() > 1 && *out.last().unwrap_or(&0) == 0 {
        out.pop();
    }
    out
}

fn limbs_rem_fixed_interruptible(
    a: &[u32],
    m: &[u32],
    should_interrupt: &dyn Fn() -> bool,
) -> Result<Vec<u32>, String> {
    let l = m.len();
    let mut r = vec![0u32; l + 1];
    let total_bits = a.len() * 32;
    for (step, bit) in (0..total_bits).rev().enumerate() {
        if step % 256 == 0 && should_interrupt() {
            return Err("RSA decrypt interrupted".to_string());
        }
        let mut carry = (a[bit / 32] >> (bit % 32)) & 1;
        for w in r.iter_mut() {
            let next = *w >> 31;
            *w = (*w << 1) | carry;
            carry = next;
        }
        if limbs_cmp(&r, m) != std::cmp::Ordering::Less {
            limbs_sub_in_place(&mut r, m);
        }
    }
    r.truncate(l);
    Ok(r)
}

fn mont_n0_inv(m0: u32) -> u32 {
    let mut inv: u32 = 1;
    for _ in 0..5 {
        inv = inv.wrapping_mul(2u32.wrapping_sub(m0.wrapping_mul(inv)));
    }
    inv.wrapping_neg()
}

// CONSTRAINT: Non-constant-time Montgomery multiplication intended solely for local client-side
// plugin script compatibility (not for exposing a network decryption oracle).
fn mont_mul(a: &[u32], b: &[u32], m: &[u32], n0_inv: u32) -> Vec<u32> {
    let l = m.len();
    debug_assert_eq!(a.len(), l);
    debug_assert_eq!(b.len(), l);
    let mut t = vec![0u32; l + 2];
    for &ai_limb in a.iter().take(l) {
        let ai = ai_limb as u64;
        let mut carry: u64 = 0;
        for j in 0..l {
            let s = (t[j] as u64) + ai * (b[j] as u64) + carry;
            t[j] = s as u32;
            carry = s >> 32;
        }
        let s1 = (t[l] as u64) + carry;
        t[l] = s1 as u32;
        t[l + 1] = (s1 >> 32) as u32;

        let u = t[0].wrapping_mul(n0_inv) as u64;
        let mut mcarry = ((t[0] as u64) + u * (m[0] as u64)) >> 32;
        for j in 1..l {
            let s = (t[j] as u64) + u * (m[j] as u64) + mcarry;
            t[j - 1] = s as u32;
            mcarry = s >> 32;
        }
        let s2 = (t[l] as u64) + mcarry;
        t[l - 1] = s2 as u32;
        t[l] = t[l + 1].wrapping_add((s2 >> 32) as u32);
        t[l + 1] = 0;
    }
    if t[l] != 0 || limbs_cmp(&t[..l], m) != std::cmp::Ordering::Less {
        limbs_sub_in_place(&mut t[..=l], m);
    }
    t.truncate(l);
    t
}

fn mont_r2_mod_m_interruptible(
    m: &[u32],
    should_interrupt: &dyn Fn() -> bool,
) -> Result<Vec<u32>, String> {
    let l = m.len();
    let mut r = vec![0u32; l + 1];
    r[0] = 1;
    let total_bits = 2 * l * 32;
    for step in 0..total_bits {
        if step % 256 == 0 && should_interrupt() {
            return Err("RSA decrypt interrupted".to_string());
        }
        let mut carry = 0u32;
        for w in r.iter_mut() {
            let next = *w >> 31;
            *w = (*w << 1) | carry;
            carry = next;
        }
        if limbs_cmp(&r, m) != std::cmp::Ordering::Less {
            limbs_sub_in_place(&mut r, m);
        }
    }
    r.truncate(l);
    Ok(r)
}

fn mod_pow_interruptible(
    base: &[u32],
    exp: &[u32],
    m: &[u32],
    should_interrupt: &dyn Fn() -> bool,
) -> Result<Vec<u32>, String> {
    let l = m.len();
    let n0_inv = mont_n0_inv(m[0]);
    let r2 = mont_r2_mod_m_interruptible(m, should_interrupt)?;
    let base_red = limbs_rem_fixed_interruptible(base, m, should_interrupt)?;
    let mut one = vec![0u32; l];
    one[0] = 1;
    let base_m = mont_mul(&base_red, &r2, m, n0_inv);
    let mut acc = mont_mul(&one, &r2, m, n0_inv);

    let mut top_bit = exp.len() * 32;
    while top_bit > 0 {
        let idx = top_bit - 1;
        if (exp[idx / 32] >> (idx % 32)) & 1 != 0 {
            break;
        }
        top_bit -= 1;
    }
    for step in 0..top_bit {
        if step % 64 == 0 && should_interrupt() {
            return Err("RSA decrypt interrupted".to_string());
        }
        let bit_idx = top_bit - 1 - step;
        acc = mont_mul(&acc, &acc, m, n0_inv);
        if (exp[bit_idx / 32] >> (bit_idx % 32)) & 1 != 0 {
            acc = mont_mul(&acc, &base_m, m, n0_inv);
        }
    }
    Ok(mont_mul(&acc, &one, m, n0_inv))
}

/// RSA PKCS#1 v1.5 decryption compatible with Venera's `Convert.decryptRsa(value, key)`.
/// Accepts PKCS#8 Base64 DER, PKCS#8/PKCS#1 PEM, or raw DER private keys.
pub fn rsa_pkcs1_decrypt_interruptible(
    ciphertext: &[u8],
    key_bytes: &[u8],
    should_interrupt: &dyn Fn() -> bool,
) -> Result<Vec<u8>, String> {
    let der = decode_rsa_key_der(key_bytes)?;
    let key = parse_rsa_private_key(&der)?;
    let k = key.n.len();
    if ciphertext.is_empty() || ciphertext.len() > k {
        return Err(format!(
            "RSA ciphertext length {} invalid for {}-byte modulus",
            ciphertext.len(),
            k
        ));
    }
    let n_limbs = limbs_from_be(key.n);
    let c_limbs = limbs_from_be(ciphertext);
    if limbs_cmp(&c_limbs, &n_limbs) != std::cmp::Ordering::Less {
        return Err("RSA ciphertext integer must be smaller than modulus".to_string());
    }

    let m_limbs = if let Some((p_be, q_be, dp_be, dq_be, qinv_be)) = key.crt {
        let p = limbs_from_be(p_be);
        let q = limbs_from_be(q_be);
        let prod = limbs_mul_full(&p, &q);
        if limbs_cmp(&prod, &n_limbs) == std::cmp::Ordering::Equal {
            let dp = limbs_from_be(dp_be);
            let dq = limbs_from_be(dq_be);
            let qinv = limbs_from_be(qinv_be);
            let m1 = mod_pow_interruptible(&c_limbs, &dp, &p, should_interrupt)?;
            let m2 = mod_pow_interruptible(&c_limbs, &dq, &q, should_interrupt)?;
            let m2_mod_p = limbs_rem_fixed_interruptible(&m2, &p, should_interrupt)?;
            let mut diff = if limbs_cmp(&m1, &m2_mod_p) != std::cmp::Ordering::Less {
                m1
            } else {
                limbs_add_full(&m1, &p)
            };
            limbs_sub_in_place(&mut diff, &m2_mod_p);
            let h_prod = limbs_mul_full(&diff, &qinv);
            let h = limbs_rem_fixed_interruptible(&h_prod, &p, should_interrupt)?;
            let hq = limbs_mul_full(&h, &q);
            limbs_add_full(&m2, &hq)
        } else {
            let d_limbs = limbs_from_be(key.d);
            mod_pow_interruptible(&c_limbs, &d_limbs, &n_limbs, should_interrupt)?
        }
    } else {
        let d_limbs = limbs_from_be(key.d);
        mod_pow_interruptible(&c_limbs, &d_limbs, &n_limbs, should_interrupt)?
    };

    let em = limbs_to_be_padded(&m_limbs, k);
    if em.len() < 11 || em[0] != 0x00 || em[1] != 0x02 {
        return Err("RSA PKCS#1 v1.5 decryption failed: invalid padding header".to_string());
    }
    let sep = em[2..]
        .iter()
        .position(|&b| b == 0x00)
        .map(|i| i + 2)
        .ok_or_else(|| "RSA PKCS#1 v1.5 decryption failed: missing separator".to_string())?;
    if sep < 10 {
        return Err("RSA PKCS#1 v1.5 decryption failed: padding too short".to_string());
    }
    Ok(em[sep + 1..].to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gbk_roundtrip_chinese_and_ascii() {
        let text = "漫画章节第01话_Test";
        let bytes = gbk_encode(text);
        assert_ne!(bytes, text.as_bytes());
        assert_eq!(gbk_decode(&bytes), text);
    }

    #[test]
    fn aes_cfb_and_ofb_roundtrip_unaligned() {
        let key16 = b"0123456789abcdef";
        let key32 = b"0123456789abcdef0123456789abcdef";
        let iv = b"abcdef0123456789";
        let msg = b"hello venera cfb/ofb stream test 12345!";

        for key in [&key16[..], &key32[..]] {
            let ct_cfb = aes_cfb_encrypt(msg, key, iv).expect("cfb enc");
            assert_eq!(ct_cfb.len(), msg.len());
            assert_ne!(ct_cfb, msg);
            let pt_cfb = aes_cfb_decrypt(&ct_cfb, key, iv).expect("cfb dec");
            assert_eq!(pt_cfb, msg);

            let ct_ofb = aes_ofb_crypt(msg, key, iv).expect("ofb enc");
            assert_eq!(ct_ofb.len(), msg.len());
            assert_ne!(ct_ofb, msg);
            let pt_ofb = aes_ofb_crypt(&ct_ofb, key, iv).expect("ofb dec");
            assert_eq!(pt_ofb, msg);
        }

        assert!(aes_cfb_encrypt(b"", b"badkey", iv).is_err());
        assert!(aes_cfb_decrypt(b"", b"badkey", iv).is_err());
        assert!(aes_ofb_crypt(b"", b"badkey", iv).is_err());
    }

    #[test]
    fn rsa_key_parsers_reject_unclosed_pem_trailing_bytes_and_degenerate_inputs() {
        assert!(decode_rsa_key_der(b"-----BEGIN PRIVATE KEY-----\nAAAA").is_err());
        assert!(decode_rsa_key_der(&vec![0x30; MAX_RSA_KEY_INPUT_BYTES + 1]).is_err());

        // Valid 64-byte odd modulus/exponent PKCS#1 with trailing garbage must fail.
        let mut body = Vec::new();
        let push_int = |buf: &mut Vec<u8>, bytes: &[u8]| {
            buf.push(0x02);
            let need_zero = bytes[0] & 0x80 != 0;
            let len = bytes.len() + usize::from(need_zero);
            buf.push(len as u8);
            if need_zero {
                buf.push(0x00);
            }
            buf.extend_from_slice(bytes);
        };
        let mut n = vec![0x81u8; 64];
        n[63] = 0x81;
        let d = vec![0x03u8; 64];
        push_int(&mut body, &[0x00]);
        push_int(&mut body, &n);
        push_int(&mut body, &[0x01, 0x00, 0x01]);
        push_int(&mut body, &d);
        let mut der = vec![0x30, 0x81, body.len() as u8];
        der.extend_from_slice(&body);
        assert!(parse_pkcs1_private_key(&der).is_ok());

        let mut with_trailing = der.clone();
        with_trailing.push(0x00);
        assert!(parse_pkcs1_private_key(&with_trailing).is_err());

        // Immediate interrupt aborts modular exponentiation cleanly.
        let ct = vec![0x01u8; 64];
        let err = rsa_pkcs1_decrypt_interruptible(&ct, &der, &|| true).unwrap_err();
        assert!(err.contains("interrupted"));
    }
}
