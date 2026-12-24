//! StrongBox approval signature verification (ECDSA P-256 / SHA-256 ASN.1).
//!
//! Everything in this module is fail-closed: base64 decoding is strict
//! RFC 4648, the X.509 SubjectPublicKeyInfo envelope must match the exact
//! P-256 layout, and canonical approval payload fields are rejected if they
//! are empty or contain control characters (newline injection defence).

use ring::signature::{UnparsedPublicKey, ECDSA_P256_SHA256_ASN1};

use super::SandboxError;

const MAX_BASE64_INPUT_BYTES: usize = 4096;
const MAX_DECODED_BYTES: usize = 3072;
const MAX_CANONICAL_FIELD_BYTES: usize = 1024;
const P256_SPKI_PREFIX: [u8; 26] = [
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
    0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
];
const P256_SPKI_DER_LEN: usize = P256_SPKI_PREFIX.len() + 65;

/// Strict RFC 4648 base64 decoder (standard alphabet, required padding,
/// canonical trailing bits). Rejects whitespace, URL-safe characters,
/// non-canonical padding, and oversized input.
pub fn decode_base64_strict(input: &str) -> Result<Vec<u8>, SandboxError> {
    if input.is_empty() {
        return Err(SandboxError::InvalidInput(
            "base64 input must not be empty".to_string(),
        ));
    }
    if input.len() > MAX_BASE64_INPUT_BYTES {
        return Err(SandboxError::InvalidInput(format!(
            "base64 input exceeds {MAX_BASE64_INPUT_BYTES} bytes"
        )));
    }
    if input.len() % 4 != 0 {
        return Err(SandboxError::InvalidInput(
            "base64 input length must be a multiple of 4".to_string(),
        ));
    }
    let bytes = input.as_bytes();
    let mut padding = 0usize;
    while padding < bytes.len() && bytes[bytes.len() - 1 - padding] == b'=' {
        padding += 1;
    }
    if padding > 2 {
        return Err(SandboxError::InvalidInput(
            "base64 padding is invalid".to_string(),
        ));
    }
    let data_len = bytes.len() - padding;
    if data_len == 0 {
        return Err(SandboxError::InvalidInput(
            "base64 input contains no data".to_string(),
        ));
    }
    if bytes[..data_len].contains(&b'=') {
        return Err(SandboxError::InvalidInput(
            "base64 padding appears before the end".to_string(),
        ));
    }
    if padding > 0 && bytes.len() % 4 != 0 {
        return Err(SandboxError::InvalidInput(
            "base64 padding is malformed".to_string(),
        ));
    }

    let mut output = Vec::with_capacity((bytes.len() / 4) * 3);
    let mut index = 0usize;
    while index < bytes.len() {
        let chunk_end = index + 4;
        let chunk = &bytes[index..chunk_end];
        let is_last = chunk_end == bytes.len();
        let chunk_padding = if !is_last {
            0
        } else if chunk[3] == b'=' && chunk[2] == b'=' {
            2
        } else if chunk[3] == b'=' {
            1
        } else {
            0
        };
        if chunk_padding > 0 && padding != chunk_padding {
            return Err(SandboxError::InvalidInput(
                "base64 padding is malformed".to_string(),
            ));
        }
        let val0 = base64_value(chunk[0])?;
        let val1 = base64_value(chunk[1])?;
        output.push((val0 << 2) | (val1 >> 4));
        if chunk_padding == 2 {
            if (val1 & 0x0f) != 0 {
                return Err(SandboxError::InvalidInput(
                    "base64 has non-canonical trailing bits".to_string(),
                ));
            }
        } else if chunk_padding == 1 {
            let val2 = base64_value(chunk[2])?;
            if (val2 & 0x03) != 0 {
                return Err(SandboxError::InvalidInput(
                    "base64 has non-canonical trailing bits".to_string(),
                ));
            }
            output.push((val1 << 4) | (val2 >> 2));
        } else {
            let val2 = base64_value(chunk[2])?;
            let val3 = base64_value(chunk[3])?;
            output.push((val1 << 4) | (val2 >> 2));
            output.push((val2 << 6) | val3);
        }
        if output.len() > MAX_DECODED_BYTES {
            return Err(SandboxError::InvalidInput(format!(
                "base64 decoded output exceeds {MAX_DECODED_BYTES} bytes"
            )));
        }
        index = chunk_end;
    }
    Ok(output)
}

fn base64_value(byte: u8) -> Result<u8, SandboxError> {
    match byte {
        b'A'..=b'Z' => Ok(byte - b'A'),
        b'a'..=b'z' => Ok(byte - b'a' + 26),
        b'0'..=b'9' => Ok(byte - b'0' + 52),
        b'+' => Ok(62),
        b'/' => Ok(63),
        _ => Err(SandboxError::InvalidInput(
            "base64 contains an invalid character".to_string(),
        )),
    }
}

/// Standard RFC 4648 base64 encoder with canonical `=` padding.
pub fn encode_base64(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut output = String::with_capacity(bytes.len().div_ceil(3) * 4);
    let mut index = 0usize;
    while index < bytes.len() {
        let remaining = bytes.len() - index;
        let b0 = bytes[index];
        let b1 = if remaining > 1 { bytes[index + 1] } else { 0 };
        let b2 = if remaining > 2 { bytes[index + 2] } else { 0 };
        output.push(ALPHABET[(b0 >> 2) as usize] as char);
        output.push(ALPHABET[(((b0 & 0x03) << 4) | (b1 >> 4)) as usize] as char);
        if remaining > 1 {
            output.push(ALPHABET[(((b1 & 0x0f) << 2) | (b2 >> 6)) as usize] as char);
        } else {
            output.push('=');
        }
        if remaining > 2 {
            output.push(ALPHABET[(b2 & 0x3f) as usize] as char);
        } else {
            output.push('=');
        }
        index += 3;
    }
    output
}

/// Extracts the raw 65-byte uncompressed P-256 point (`0x04 || X || Y`) from
/// an X.509 SubjectPublicKeyInfo DER blob. Rejects every other curve, key
/// format, or length.
pub fn extract_p256_uncompressed_point(spki_der: &[u8]) -> Result<[u8; 65], SandboxError> {
    if spki_der.len() != P256_SPKI_DER_LEN {
        return Err(SandboxError::InvalidInput(format!(
            "P-256 SPKI DER must be exactly {P256_SPKI_DER_LEN} bytes, got {}",
            spki_der.len()
        )));
    }
    if spki_der[..P256_SPKI_PREFIX.len()] != P256_SPKI_PREFIX {
        return Err(SandboxError::InvalidInput(
            "SPKI DER is not a P-256 id-ecPublicKey SubjectPublicKeyInfo".to_string(),
        ));
    }
    let point_slice = &spki_der[P256_SPKI_PREFIX.len()..];
    if point_slice.first().copied() != Some(0x04) {
        return Err(SandboxError::InvalidInput(
            "P-256 public key must be in uncompressed point form".to_string(),
        ));
    }
    let mut point = [0u8; 65];
    point.copy_from_slice(point_slice);
    Ok(point)
}

/// Validates a base64-encoded P-256 SPKI public key and returns its raw
/// uncompressed point bytes.
pub fn validate_p256_spki_b64(pubkey_spki_b64: &str) -> Result<[u8; 65], SandboxError> {
    let der = decode_base64_strict(pubkey_spki_b64)?;
    extract_p256_uncompressed_point(&der)
}

/// Builds the canonical base64 SPKI string from a 65-byte uncompressed
/// P-256 point.
pub fn build_p256_spki_b64_from_uncompressed_point(point: &[u8]) -> Result<String, SandboxError> {
    if point.len() != 65 || point.first().copied() != Some(0x04) {
        return Err(SandboxError::InvalidInput(
            "P-256 public key point must be 65 bytes starting with 0x04".to_string(),
        ));
    }
    let mut der = Vec::with_capacity(P256_SPKI_DER_LEN);
    der.extend_from_slice(&P256_SPKI_PREFIX);
    der.extend_from_slice(point);
    Ok(encode_base64(&der))
}

fn validate_canonical_field(label: &str, value: &str) -> Result<(), SandboxError> {
    if value.trim().is_empty() {
        return Err(SandboxError::InvalidInput(format!(
            "canonical approval field {label} must not be empty"
        )));
    }
    if value.len() > MAX_CANONICAL_FIELD_BYTES {
        return Err(SandboxError::InvalidInput(format!(
            "canonical approval field {label} is too long"
        )));
    }
    if value.chars().any(char::is_control) {
        return Err(SandboxError::InvalidInput(format!(
            "canonical approval field {label} contains control characters"
        )));
    }
    Ok(())
}

/// Builds the exact UTF-8 canonical payload signed by StrongBox:
///
/// `abel-approval-v1\n<approval_id>\n<intent_hash>\n<workspace_base_rev>\n<data_egress_scope>\n<nonce>\n<expires_at_ms>\n<ledger_seq_id>\n<decision>`
///
/// The payload has no trailing newline.
#[allow(clippy::too_many_arguments)]
pub fn build_canonical_approval_payload(
    approval_id: &str,
    intent_hash: &str,
    workspace_base_rev: &str,
    data_egress_scope: &str,
    nonce: &str,
    expires_at_ms: i64,
    ledger_seq_id: i64,
    decision: &str,
) -> Result<String, SandboxError> {
    validate_canonical_field("approval_id", approval_id)?;
    validate_canonical_field("intent_hash", intent_hash)?;
    validate_canonical_field("workspace_base_rev", workspace_base_rev)?;
    validate_canonical_field("data_egress_scope", data_egress_scope)?;
    validate_canonical_field("nonce", nonce)?;
    validate_canonical_field("decision", decision)?;
    if !matches!(decision, "approve" | "deny") {
        return Err(SandboxError::InvalidInput(
            "decision must be approve or deny".to_string(),
        ));
    }
    if expires_at_ms < 0 || ledger_seq_id < 0 {
        return Err(SandboxError::InvalidInput(
            "expires_at_ms and ledger_seq_id must be non-negative".to_string(),
        ));
    }
    Ok(format!(
        "abel-approval-v1\n{approval_id}\n{intent_hash}\n{workspace_base_rev}\n{data_egress_scope}\n{nonce}\n{expires_at_ms}\n{ledger_seq_id}\n{decision}"
    ))
}

/// Verifies a base64 DER ECDSA P-256 / SHA-256 signature over the canonical
/// approval payload using the registered StrongBox SPKI public key.
pub fn verify_approval_signature(
    pubkey_spki_b64: &str,
    canonical_payload: &str,
    signature_der_b64: &str,
) -> Result<(), SandboxError> {
    let raw_point = validate_p256_spki_b64(pubkey_spki_b64)?;
    let signature_der = decode_base64_strict(signature_der_b64)?;
    if signature_der.is_empty() || signature_der.len() > 128 {
        return Err(SandboxError::InvalidInput(
            "signature DER length is invalid".to_string(),
        ));
    }
    UnparsedPublicKey::new(&ECDSA_P256_SHA256_ASN1, raw_point.as_slice())
        .verify(canonical_payload.as_bytes(), &signature_der)
        .map_err(|_| {
            SandboxError::InvalidInput("ECDSA P-256 signature verification failed".to_string())
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strict_base64_rejects_malformed_inputs() {
        assert!(decode_base64_strict("").is_err());
        assert!(decode_base64_strict("QQ").is_err());
        assert!(decode_base64_strict("QQ==").is_ok());
        assert!(decode_base64_strict("QR==").is_err());
        assert!(decode_base64_strict("Q=== ").is_err());
        assert!(decode_base64_strict("QQ==QQ==").is_err());
        assert!(decode_base64_strict("SGVs bG8=").is_err());
        assert!(decode_base64_strict("SGVsbG8_").is_err());
        assert_eq!(encode_base64(b"hello"), "aGVsbG8=");
        assert_eq!(decode_base64_strict("aGVsbG8=").unwrap(), b"hello");
    }
}