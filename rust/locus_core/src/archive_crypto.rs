use base64::Engine;
use ed25519_dalek::{Signature, VerifyingKey};
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Write};
use std::path::Path;

struct BoundedWriter<W: Write> {
    inner: W,
    written: u64,
    max_bytes: u64,
}

impl<W: Write> BoundedWriter<W> {
    fn new(inner: W, max_bytes: u64) -> Self {
        Self {
            inner,
            written: 0,
            max_bytes,
        }
    }
}

impl<W: Write> Write for BoundedWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let next = self
            .written
            .checked_add(buf.len() as u64)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "解压大小溢出"))?;
        if next > self.max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("解压体积超过上限 ({} bytes)", self.max_bytes),
            ));
        }
        let n = self.inner.write(buf)?;
        self.written += n as u64;
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

/// Streaming `.xz` decompression with a hard `max_bytes` cap and automatic cleanup on error.
pub fn unxz_file(src_path: &str, dst_path: &str, max_bytes: u64) -> Result<u64, String> {
    if src_path.trim().is_empty() || dst_path.trim().is_empty() {
        return Err("unxz 路径不能为空".to_string());
    }
    if max_bytes == 0 {
        return Err("unxz maxBytes 必须大于 0".to_string());
    }
    let src = File::open(src_path).map_err(|e| format!("打开 xz 源文件失败: {e}"))?;
    let mut reader = BufReader::with_capacity(64 * 1024, src);

    let dst = File::create(dst_path).map_err(|e| format!("创建解压目标文件失败: {e}"))?;
    let mut writer = BoundedWriter::new(BufWriter::with_capacity(64 * 1024, dst), max_bytes);

    let result = lzma_rs::xz_decompress(&mut reader, &mut writer)
        .map_err(|e| format!("xz 解压失败: {e}"))
        .and_then(|()| {
            writer
                .flush()
                .map_err(|e| format!("刷新解压输出失败: {e}"))?;
            let written = writer.written;
            let file = writer
                .inner
                .into_inner()
                .map_err(|e| format!("提交解压缓冲失败: {e}"))?;
            file.sync_all()
                .map_err(|e| format!("同步解压文件落盘失败: {e}"))?;
            Ok(written)
        });

    if result.is_err() {
        let _ = fs::remove_file(Path::new(dst_path));
    }
    result
}

fn decode_hex(raw: &str) -> Option<Vec<u8>> {
    let s = raw.trim();
    if !s.len().is_multiple_of(2) {
        return None;
    }
    let mut out = Vec::with_capacity(s.len() / 2);
    let bytes = s.as_bytes();
    for i in (0..bytes.len()).step_by(2) {
        let hi = (bytes[i] as char).to_digit(16)?;
        let lo = (bytes[i + 1] as char).to_digit(16)?;
        out.push(((hi << 4) | lo) as u8);
    }
    Some(out)
}

fn decode_fixed_bytes<const N: usize>(raw: &str) -> Result<[u8; N], String> {
    let trimmed = raw.trim();
    let decoded = if trimmed.len() == N * 2 {
        decode_hex(trimmed)
    } else {
        None
    }
    .or_else(|| base64::engine::general_purpose::STANDARD.decode(trimmed).ok())
    .or_else(|| {
        base64::engine::general_purpose::STANDARD_NO_PAD
            .decode(trimmed)
            .ok()
    })
    .ok_or_else(|| format!("无效的 {N} 字节编码"))?;
    decoded
        .try_into()
        .map_err(|_| format!("长度必须为 {N} 字节"))
}

/// Strict Ed25519 signature verification for signed `cores-manifest.json` payloads.
pub fn verify_ed25519(
    public_key_encoded: &str,
    message_b64: &str,
    signature_encoded: &str,
) -> Result<bool, String> {
    let pk_bytes: [u8; 32] = decode_fixed_bytes(public_key_encoded)?;
    let sig_bytes: [u8; 64] = match decode_fixed_bytes(signature_encoded) {
        Ok(b) => b,
        Err(_) => return Ok(false),
    };
    let msg = base64::engine::general_purpose::STANDARD
        .decode(message_b64.trim())
        .map_err(|e| format!("message base64 解码失败: {e}"))?;
    let verifying_key = match VerifyingKey::from_bytes(&pk_bytes) {
        Ok(k) => k,
        Err(_) => return Ok(false),
    };
    let signature = Signature::from_bytes(&sig_bytes);
    Ok(verifying_key.verify_strict(&msg, &signature).is_ok())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ed25519_dalek::{Signer, SigningKey};
    use std::io::Cursor;

    fn make_xz(payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut cursor = Cursor::new(payload);
        lzma_rs::xz_compress(&mut cursor, &mut out).expect("xz compress");
        out
    }

    #[test]
    fn unxz_normal_overflow_and_corrupt_streams() {
        let dir = std::env::temp_dir().join(format!(
            "locus-unxz-test-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let payload = b"locus-singbox-payload-".repeat(2048); // ~45 KiB
        let xz_bytes = make_xz(&payload);
        let src = dir.join("sample.xz");
        let dst = dir.join("sample.out");
        fs::write(&src, &xz_bytes).unwrap();

        // 1. Normal decompression succeeds and matches byte-for-byte.
        let written = unxz_file(src.to_str().unwrap(), dst.to_str().unwrap(), 1024 * 1024).unwrap();
        assert_eq!(written, payload.len() as u64);
        assert_eq!(fs::read(&dst).unwrap(), payload);

        // 2. Overflow beyond max_bytes fails and cleans up output file.
        let dst_over = dir.join("over.out");
        let err = unxz_file(src.to_str().unwrap(), dst_over.to_str().unwrap(), 1024).unwrap_err();
        assert!(err.contains("上限") || err.contains("xz 解压失败"), "got: {err}");
        assert!(!dst_over.exists(), "partial overflow file must be removed");

        // 3. Corrupt xz stream fails and cleans up output file.
        let corrupt_src = dir.join("corrupt.xz");
        let dst_corrupt = dir.join("corrupt.out");
        fs::write(&corrupt_src, b"\xfd7zXZ\x00not-a-valid-stream").unwrap();
        assert!(unxz_file(
            corrupt_src.to_str().unwrap(),
            dst_corrupt.to_str().unwrap(),
            1024 * 1024
        )
        .is_err());
        assert!(!dst_corrupt.exists(), "partial corrupt file must be removed");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ed25519_verification_accepts_valid_and_rejects_tampered() {
        let seed = [7u8; 32];
        let signing = SigningKey::from_bytes(&seed);
        let pk_hex: String = signing
            .verifying_key()
            .to_bytes()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        let msg = br#"{"schema":2,"manifestSeq":2026122001}"#;
        let sig = signing.sign(msg);
        let msg_b64 = base64::engine::general_purpose::STANDARD.encode(msg);
        let sig_b64 = base64::engine::general_purpose::STANDARD.encode(sig.to_bytes());
        let sig_hex: String = sig.to_bytes().iter().map(|b| format!("{b:02x}")).collect();

        assert!(verify_ed25519(&pk_hex, &msg_b64, &sig_b64).unwrap());
        assert!(verify_ed25519(&pk_hex, &msg_b64, &sig_hex).unwrap());

        let tampered_b64 = base64::engine::general_purpose::STANDARD
            .encode(br#"{"schema":2,"manifestSeq":2026122002}"#);
        assert!(!verify_ed25519(&pk_hex, &tampered_b64, &sig_b64).unwrap());
        assert!(!verify_ed25519(&pk_hex, &msg_b64, "not-a-signature").unwrap());
    }
}
