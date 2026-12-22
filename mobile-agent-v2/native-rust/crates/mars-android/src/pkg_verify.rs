use std::{
    fs::{self, File},
    io::{self, Read},
    sync::Arc,
};

use sha2::{Digest, Sha256};

use crate::{sanitize_detail, OfflineNativeError};

const CHUNK_BYTES: usize = 64 * 1024;

#[derive(uniffi::Object)]
pub struct OfflinePackageVerifier;

#[uniffi::export]
impl OfflinePackageVerifier {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self)
    }

    /// Verify a regular file against its expected byte count and a 64-digit hex SHA-256.
    pub fn verify_file(
        &self,
        file_path: String,
        expected_size: u64,
        expected_sha256: String,
    ) -> Result<(), OfflineNativeError> {
        let expected = decode_sha256(&expected_sha256)?;
        require_regular_file(&fs::metadata(&file_path).map_err(io_error)?)?;
        let mut file = File::open(file_path).map_err(io_error)?;
        let metadata = file.metadata().map_err(io_error)?;
        require_regular_file(&metadata)?;
        check_size(expected_size, metadata.len())?;

        let mut hasher = Sha256::new();
        let mut buffer = [0_u8; CHUNK_BYTES];
        let mut bytes_read = 0_u64;
        loop {
            let count = match file.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => count,
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err) => return Err(io_error(err)),
            };
            bytes_read += count as u64;
            if bytes_read > expected_size {
                return Err(OfflineNativeError::SizeMismatch {
                    expected: expected_size,
                    actual: bytes_read,
                });
            }
            hasher.update(&buffer[..count]);
        }
        check_size(expected_size, bytes_read)?;
        let actual: [u8; 32] = hasher.finalize().into();
        if actual != expected {
            return Err(OfflineNativeError::Sha256Mismatch);
        }
        Ok(())
    }
}

fn check_size(expected: u64, actual: u64) -> Result<(), OfflineNativeError> {
    if expected == actual {
        Ok(())
    } else {
        Err(OfflineNativeError::SizeMismatch { expected, actual })
    }
}

fn require_regular_file(metadata: &fs::Metadata) -> Result<(), OfflineNativeError> {
    if metadata.is_file() {
        Ok(())
    } else {
        Err(OfflineNativeError::Io {
            msg: "package path must refer to a regular file".into(),
        })
    }
}

fn io_error(err: io::Error) -> OfflineNativeError {
    OfflineNativeError::Io {
        msg: sanitize_detail(err.to_string()),
    }
}

fn decode_sha256(hex: &str) -> Result<[u8; 32], OfflineNativeError> {
    let invalid_digest = || OfflineNativeError::InvalidInput {
        msg: "expected SHA-256 must contain exactly 64 hexadecimal digits".into(),
    };
    if hex.len() != 64 {
        return Err(invalid_digest());
    }
    let mut digest = [0_u8; 32];
    for (output, pair) in digest.iter_mut().zip(hex.as_bytes().chunks_exact(2)) {
        let high = char::from(pair[0])
            .to_digit(16)
            .ok_or_else(invalid_digest)?;
        let low = char::from(pair[1])
            .to_digit(16)
            .ok_or_else(invalid_digest)?;
        *output = ((high << 4) | low) as u8;
    }
    Ok(digest)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::TempDirGuard;

    const ABC_HASH: &str = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    const EMPTY_HASH: &str = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    const MILLION_A_HASH: &str = "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0";

    #[test]
    fn verifies_known_vectors_including_multiple_chunks_and_empty_file() {
        let dir = TempDirGuard::new("package_vectors");
        let path = dir.path().join("package.bin");
        let verifier = OfflinePackageVerifier::new();
        let many = vec![b'a'; 1_000_000];
        for (data, sha256) in [
            (&b""[..], EMPTY_HASH),
            (b"abc", ABC_HASH),
            (&many, MILLION_A_HASH),
        ] {
            fs::write(&path, data).unwrap();
            verifier
                .verify_file(
                    path.to_string_lossy().into_owned(),
                    data.len() as u64,
                    sha256.to_ascii_uppercase(),
                )
                .unwrap();
        }
    }

    #[test]
    fn distinguishes_invalid_digest_size_mismatch_and_same_size_corruption() {
        let dir = TempDirGuard::new("package_mismatches");
        let path = dir.path().join("package.bin");
        fs::write(&path, b"abd").unwrap();
        let path = path.to_string_lossy().into_owned();
        let verifier = OfflinePackageVerifier::new();
        for malformed in [
            "",
            &"g".repeat(64),
            &"水".repeat(22),
            &format!(" {ABC_HASH}"),
        ] {
            assert!(matches!(
                verifier.verify_file(path.clone(), 3, malformed.into()),
                Err(OfflineNativeError::InvalidInput { .. })
            ));
        }
        for size in [2, 4] {
            assert!(matches!(
                verifier.verify_file(path.clone(), size, ABC_HASH.into()),
                Err(OfflineNativeError::SizeMismatch { expected, actual: 3 }) if expected == size
            ));
        }
        assert!(matches!(
            verifier.verify_file(path, 3, ABC_HASH.into()),
            Err(OfflineNativeError::Sha256Mismatch)
        ));
    }

    #[test]
    fn rejects_missing_paths_and_directories() {
        let dir = TempDirGuard::new("package_paths");
        let verifier = OfflinePackageVerifier::new();
        for path in [dir.path().to_owned(), dir.path().join("missing")] {
            assert!(matches!(
                verifier.verify_file(path.to_string_lossy().into_owned(), 0, EMPTY_HASH.into()),
                Err(OfflineNativeError::Io { .. })
            ));
        }
    }
}
