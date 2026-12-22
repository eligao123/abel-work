//! Pairing short-link encoding and LAN direct-address selection.
//!
//! The short-link format is `abel://p1/<base64url_nopad(compact_json)>`, where
//! `compact_json` is the existing `abel-hostd.pairing.v1` ticket document with
//! no extra whitespace. Existing `--pair --json` output stays raw JSON.

use std::net::{IpAddr, SocketAddr};

pub const TICKET_LINK_PREFIX: &str = "abel://p1/";
pub const MAX_DIRECT_ADDRS: usize = 4;

const B64URL_ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

pub fn base64url_encode_nopad(bytes: &[u8]) -> String {
    let mut out = String::with_capacity((bytes.len() * 4 + 2) / 3);
    let mut index = 0usize;
    while index + 3 <= bytes.len() {
        let chunk = ((bytes[index] as u32) << 16)
            | ((bytes[index + 1] as u32) << 8)
            | (bytes[index + 2] as u32);
        out.push(B64URL_ALPHABET[((chunk >> 18) & 0x3f) as usize] as char);
        out.push(B64URL_ALPHABET[((chunk >> 12) & 0x3f) as usize] as char);
        out.push(B64URL_ALPHABET[((chunk >> 6) & 0x3f) as usize] as char);
        out.push(B64URL_ALPHABET[(chunk & 0x3f) as usize] as char);
        index += 3;
    }
    match bytes.len() - index {
        1 => {
            let chunk = (bytes[index] as u32) << 16;
            out.push(B64URL_ALPHABET[((chunk >> 18) & 0x3f) as usize] as char);
            out.push(B64URL_ALPHABET[((chunk >> 12) & 0x3f) as usize] as char);
        }
        2 => {
            let chunk = ((bytes[index] as u32) << 16) | ((bytes[index + 1] as u32) << 8);
            out.push(B64URL_ALPHABET[((chunk >> 18) & 0x3f) as usize] as char);
            out.push(B64URL_ALPHABET[((chunk >> 12) & 0x3f) as usize] as char);
            out.push(B64URL_ALPHABET[((chunk >> 6) & 0x3f) as usize] as char);
        }
        _ => {}
    }
    out
}

pub fn base64url_decode_nopad(input: &str) -> Result<Vec<u8>, String> {
    if input.is_empty() {
        return Ok(Vec::new());
    }
    if input.len() % 4 == 1 {
        return Err("invalid base64url length".to_string());
    }
    let mut out = Vec::with_capacity(input.len() * 3 / 4);
    let mut buffer: u32 = 0;
    let mut bit_count: u32 = 0;
    for byte in input.bytes() {
        let value = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'-' => 62,
            b'_' => 63,
            _ => return Err("invalid base64url character".to_string()),
        } as u32;
        buffer = (buffer << 6) | value;
        bit_count += 6;
        if bit_count >= 8 {
            bit_count -= 8;
            out.push(((buffer >> bit_count) & 0xff) as u8);
        }
    }
    if bit_count > 0 {
        let mask = (1u32 << bit_count) - 1;
        if buffer & mask != 0 {
            return Err("non-canonical base64url trailing bits".to_string());
        }
    }
    Ok(out)
}

pub fn encode_ticket_link(compact_json: &str) -> String {
    format!(
        "{}{}",
        TICKET_LINK_PREFIX,
        base64url_encode_nopad(compact_json.as_bytes())
    )
}

pub fn decode_ticket_link(link: &str) -> Result<String, String> {
    let trimmed = link.trim();
    let prefix = TICKET_LINK_PREFIX.as_bytes();
    let bytes = trimmed.as_bytes();
    if bytes.len() < prefix.len() || !bytes[..prefix.len()].eq_ignore_ascii_case(prefix) {
        return Err("ticket link has an unsupported prefix".to_string());
    }
    let payload = &trimmed[prefix.len()..];
    if payload.is_empty() {
        return Err("ticket link payload is empty".to_string());
    }
    let decoded = base64url_decode_nopad(payload)?;
    String::from_utf8(decoded).map_err(|_| "ticket link payload is not valid UTF-8".to_string())
}

pub fn is_eligible_direct_addr(addr: &SocketAddr) -> bool {
    match addr.ip() {
        IpAddr::V4(ip) => !(ip.is_unspecified() || ip.is_loopback() || ip.is_link_local()),
        IpAddr::V6(ip) => {
            !(ip.is_unspecified() || ip.is_loopback() || ip.is_unicast_link_local())
        }
    }
}

fn direct_addr_rank(addr: &SocketAddr) -> u8 {
    match addr.ip() {
        IpAddr::V4(ip) => {
            let octets = ip.octets();
            if octets[0] == 192 && octets[1] == 168 {
                0
            } else if octets[0] == 10 {
                1
            } else if octets[0] == 172 && (16..=31).contains(&octets[1]) {
                2
            } else {
                3
            }
        }
        IpAddr::V6(_) => 4,
    }
}

/// Filters unusable addresses, places explicit `--advertise-addr` values first,
/// prioritizes common private LAN IPv4 ranges, deduplicates exact socket
/// addresses, and keeps at most four direct endpoints for QR density control.
pub fn select_direct_addrs<I>(candidates: I, advertise: &[SocketAddr]) -> Vec<SocketAddr>
where
    I: IntoIterator<Item = SocketAddr>,
{
    let mut selected: Vec<SocketAddr> = Vec::new();
    let mut push_unique = |addr: SocketAddr| {
        if selected.len() >= MAX_DIRECT_ADDRS || !is_eligible_direct_addr(&addr) {
            return;
        }
        if !selected.contains(&addr) {
            selected.push(addr);
        }
    };
    for addr in advertise {
        push_unique(*addr);
    }
    let mut candidates: Vec<SocketAddr> = candidates
        .into_iter()
        .filter(is_eligible_direct_addr)
        .collect();
    candidates.sort_by_key(|addr| (direct_addr_rank(addr), *addr));
    for addr in candidates {
        push_unique(addr);
    }
    selected
}

#[cfg(test)]
mod tests {
    use super::*;

    fn addr(text: &str) -> SocketAddr {
        text.parse().unwrap()
    }

    #[test]
    fn base64url_matches_known_vectors_and_round_trips() {
        assert_eq!(base64url_encode_nopad(b""), "");
        assert_eq!(base64url_encode_nopad(b"f"), "Zg");
        assert_eq!(base64url_encode_nopad(b"fo"), "Zm8");
        assert_eq!(base64url_encode_nopad(b"foo"), "Zm9v");
        assert_eq!(base64url_encode_nopad(b"foobar"), "Zm9vYmFy");
        for sample in [b"".as_slice(), b"a", b"ab", b"abc", b"hello world"] {
            let encoded = base64url_encode_nopad(sample);
            assert!(!encoded.contains('='));
            assert_eq!(base64url_decode_nopad(&encoded).unwrap(), sample);
        }
        assert!(base64url_decode_nopad("a").is_err());
        assert!(base64url_decode_nopad("Zg=").is_err());
        assert!(base64url_decode_nopad("Zg+").is_err());
        assert!(base64url_decode_nopad("Zh").is_err());
    }

    #[test]
    fn ticket_link_round_trips_compact_json_and_rejects_bad_payloads() {
        let compact = r#"{"schema":"abel-hostd.pairing.v1","host_node_id":"abc","ttl_secs":120}"#;
        let link = encode_ticket_link(compact);
        assert!(link.starts_with(TICKET_LINK_PREFIX));
        assert!(!link.contains('='));
        assert!(!link.contains('\n'));
        assert_eq!(decode_ticket_link(&link).unwrap(), compact);
        assert_eq!(
            decode_ticket_link(&format!("  ABEL://P1/{}  ", &link[TICKET_LINK_PREFIX.len()..])).unwrap(),
            compact
        );
        assert!(decode_ticket_link("abel://p2/Zm9v").is_err());
        assert!(decode_ticket_link("abel://p1/").is_err());
        assert!(decode_ticket_link("abel://p1/***").is_err());
        let bad_utf8 = base64url_encode_nopad(&[0xff, 0xfe]);
        assert!(decode_ticket_link(&format!("abel://p1/{bad_utf8}")).is_err());
    }

    #[test]
    fn direct_addr_filtering_prioritizes_advertise_and_private_lan() {
        let candidates = vec![
            addr("0.0.0.0:4000"),
            addr("127.0.0.1:4000"),
            addr("169.254.10.20:4000"),
            addr("[::]:4000"),
            addr("[::1]:4000"),
            addr("[fe80::1]:4000"),
            addr("203.0.113.5:4000"),
            addr("172.20.1.5:4000"),
            addr("10.0.0.9:4000"),
            addr("192.168.1.20:4000"),
            addr("192.168.1.10:4000"),
            addr("192.168.1.10:4000"),
            addr("[2001:db8::5]:4000"),
        ];
        let advertise = vec![addr("198.51.100.7:4433"), addr("198.51.100.7:4433")];
        let selected = select_direct_addrs(candidates, &advertise);
        assert_eq!(
            selected,
            vec![
                addr("198.51.100.7:4433"),
                addr("192.168.1.10:4000"),
                addr("192.168.1.20:4000"),
                addr("10.0.0.9:4000"),
            ]
        );
        assert_eq!(selected.len(), MAX_DIRECT_ADDRS);
    }

    #[test]
    fn direct_addr_selection_drops_disallowed_advertise_and_handles_empty() {
        let advertise = vec![addr("127.0.0.2:4000"), addr("[::1]:4000")];
        assert!(select_direct_addrs(Vec::new(), &advertise).is_empty());
        let selected = select_direct_addrs(vec![addr("10.1.2.3:9000")], &advertise);
        assert_eq!(selected, vec![addr("10.1.2.3:9000")]);
    }
}
