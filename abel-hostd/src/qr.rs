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

/// Renders `text` as a QR code using half-block characters (`▀`, `▄`, `█`,
/// space). Each character encodes two vertical modules, width equals the
/// module count including a full four-module quiet zone.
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
                (true, true) => '█',
                (true, false) => '▀',
                (false, true) => '▄',
                (false, false) => ' ',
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
        chars.iter().take(QUIET_ZONE_MODULES).all(|c| *c == ' ')
            && chars
                .iter()
                .rev()
                .take(QUIET_ZONE_MODULES)
                .all(|c| *c == ' ')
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
        assert!(top.iter().all(|c| *c == ' '));
        assert!(bottom.iter().all(|c| *c == ' '));
        assert!(qr
            .lines
            .iter()
            .any(|line| line.chars().any(|c| matches!(c, '▀' | '▄' | '█'))));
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
