//! Compact UTF-8 half-block terminal QR rendering backed by `qrcodegen`.

use qrcodegen::{QrCode, QrCodeEcc};

pub const QUIET_ZONE_MODULES: usize = 4;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TerminalQr {
    pub lines: Vec<String>,
    pub columns: usize,
    pub rows: usize,
    pub total_modules: usize,
}

impl TerminalQr {
    pub fn render_text(&self) -> String {
        self.lines.join("\n")
    }
}

fn module_at(code: &QrCode, x: usize, y: usize, total: usize) -> bool {
    let quiet_zone = QUIET_ZONE_MODULES;
    if x < quiet_zone || y < quiet_zone || x >= total - quiet_zone || y >= total - quiet_zone {
        return false;
    }
    code.get_module((x - quiet_zone) as i32, (y - quiet_zone) as i32)
}

/// Renders `text` as a QR code for dark terminal backgrounds (Windows Terminal,
/// WSL) using inverted half-block polarity: logical light modules are drawn
/// with bright characters and dark modules with the terminal background, so the
/// QR appears dark-on-light with a solid four-module bright quiet zone.
///
/// Each character encodes two vertical modules: `' '` is dark/dark, `▄` is
/// dark/light, `▀` is light/dark, and `█` is light/light (including the quiet
/// zone and any odd trailing padding row). Output is plain UTF-8 text with no
/// ANSI escape sequences. Width equals the module count including the quiet
/// zone; height is `ceil(total_modules / 2)`.
pub fn render_terminal_qr(text: &str) -> Result<TerminalQr, String> {
    let code = QrCode::encode_text(text, QrCodeEcc::Low)
        .map_err(|_| "pairing link is too long to fit in a QR code".to_string())?;
    let size = code.size() as usize;
    let total = size + QUIET_ZONE_MODULES * 2;
    let columns = total;
    let rows = (total + 1) / 2;
    let mut lines = Vec::with_capacity(rows);
    for row in 0..rows {
        let top_y = row * 2;
        let bottom_y = top_y + 1;
        let mut line = String::with_capacity(columns * 3);
        for x in 0..columns {
            let top = module_at(&code, x, top_y, total);
            let bottom = module_at(&code, x, bottom_y, total);
            line.push(match (top, bottom) {
                (true, true) => ' ',
                (true, false) => '▄',
                (false, true) => '▀',
                (false, false) => '█',
            });
        }
        lines.push(line);
    }
    Ok(TerminalQr {
        lines,
        columns,
        rows,
        total_modules: total,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn has_quiet_zone(line: &str) -> bool {
        let chars: Vec<char> = line.chars().collect();
        chars
            .iter()
            .take(QUIET_ZONE_MODULES)
            .all(|c| *c == '█')
            && chars
                .iter()
                .rev()
                .take(QUIET_ZONE_MODULES)
                .all(|c| *c == '█')
    }

    #[test]
    fn renders_half_block_qr_with_full_quiet_zone() {
        let qr = render_terminal_qr("abel://p1/Zm9vYmFy").unwrap();
        assert!(qr.total_modules >= 21 + QUIET_ZONE_MODULES * 2);
        assert_eq!(qr.columns, qr.total_modules);
        assert_eq!(qr.rows, (qr.total_modules + 1) / 2);
        assert_eq!(qr.lines.len(), qr.rows);
        for line in &qr.lines {
            assert_eq!(line.chars().count(), qr.columns);
            assert!(line.chars().all(|c| matches!(c, '▀' | '▄' | '█' | ' ')));
            assert!(has_quiet_zone(line));
        }
        let top: Vec<char> = qr.lines[0].chars().collect();
        let bottom: Vec<char> = qr.lines[qr.lines.len() - 1].chars().collect();
        assert!(top.iter().all(|c| *c == '█'));
        assert!(bottom.iter().all(|c| *c == '█'));
        let body = &qr.lines[1..qr.lines.len() - 1];
        assert!(body.iter().any(|line| line.contains(' ')));
        assert!(body.iter().any(|line| line.contains('▀')));
        assert!(body.iter().any(|line| line.contains('▄')));
    }

    #[test]
    fn renders_dense_pairing_link_with_inverted_dark_terminal_polarity() {
        let host_node_id = "a".repeat(64);
        let pair_token = "0123456789abcdef".repeat(4);
        let host_label = format!("Abel Workstation {}", "X".repeat(48));
        let relay_hint = "https://relay.example.invalid/abel/relay-01";
        let compact_json = format!(
            r#"{{"schema":"abel-hostd.pairing.v1","host_node_id":"{host_node_id}","addr":"192.168.1.42:4000","relay_hint":"{relay_hint}","host_label":"{host_label}","pair_token":"{pair_token}","fingerprint":"1a2b3c4d","expires_at":"2027-01-15T08:02:00Z","ttl_secs":120}}"#
        );
        let link = crate::ticket::encode_ticket_link(&compact_json);
        assert!(link.starts_with("abel://p1/"));
        assert!(
            (590..=615).contains(&link.len()),
            "expected a dense ~600-char pairing link, got {} chars",
            link.len()
        );

        let qr = render_terminal_qr(&link).unwrap();
        assert!(qr.total_modules >= 65 + QUIET_ZONE_MODULES * 2);
        assert_eq!(qr.columns, qr.total_modules);
        assert_eq!(qr.rows, (qr.total_modules + 1) / 2);
        assert_eq!(qr.lines.len(), qr.rows);
        for line in &qr.lines {
            assert_eq!(line.chars().count(), qr.columns);
            assert!(has_quiet_zone(line), "line must have a bright quiet zone");
        }
        let top: Vec<char> = qr.lines[0].chars().collect();
        let bottom: Vec<char> = qr.lines[qr.lines.len() - 1].chars().collect();
        assert!(top.iter().all(|c| *c == '█'));
        assert!(bottom.iter().all(|c| *c == '█'));

        let corner_row = qr.lines[QUIET_ZONE_MODULES / 2].chars().collect::<Vec<_>>();
        assert_eq!(corner_row[QUIET_ZONE_MODULES], ' ');

        let rendered = qr.render_text();
        assert!(!rendered.contains('\u{1b}'));
        assert!(!rendered.contains('['));
    }

    #[test]
    fn compact_half_block_has_no_ansi_and_handles_oversized_input() {
        let qr = render_terminal_qr("abel://p1/abcdefghijklmnopqrstuvwxyz").unwrap();
        let rendered = qr.render_text();
        assert!(!rendered.contains('\u{1b}'));
        assert!(!rendered.contains('['));
        let too_long = "a".repeat(5000);
        assert!(render_terminal_qr(&too_long).is_err());
    }
}
