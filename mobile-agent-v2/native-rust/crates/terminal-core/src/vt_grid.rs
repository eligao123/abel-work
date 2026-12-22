use std::collections::VecDeque;

use vte::{Params, Parser, Perform};

use crate::TerminalError;

pub const DEFAULT_COLS: u16 = 80;
pub const DEFAULT_ROWS: u16 = 24;
pub const DEFAULT_SCROLLBACK_LIMIT: usize = 2_000;
pub const MAX_COLS: u16 = 512;
pub const MAX_ROWS: u16 = 256;
pub const MAX_SCROLLBACK_LIMIT: usize = 10_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum TerminalColor {
    #[default]
    Default,
    Indexed(u8),
    Rgb {
        r: u8,
        g: u8,
        b: u8,
    },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct CellStyle {
    pub fg: TerminalColor,
    pub bg: TerminalColor,
    pub bold: bool,
    pub italic: bool,
    pub underline: bool,
    pub inverse: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Cell {
    ch: char,
    style: CellStyle,
}

impl Default for Cell {
    fn default() -> Self {
        Self {
            ch: ' ',
            style: CellStyle::default(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScreenSpan {
    pub text: String,
    pub fg: TerminalColor,
    pub bg: TerminalColor,
    pub bold: bool,
    pub italic: bool,
    pub underline: bool,
    pub inverse: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ScreenLine {
    pub row: u16,
    pub text: String,
    pub spans: Vec<ScreenSpan>,
}

pub struct VtGrid {
    parser: Parser,
    state: GridState,
}

impl VtGrid {
    pub fn new(cols: u16, rows: u16, scrollback_limit: usize) -> Result<Self, TerminalError> {
        validate_dimensions(cols, rows)?;
        if scrollback_limit > MAX_SCROLLBACK_LIMIT {
            return Err(TerminalError::InvalidConfig {
                detail: format!(
                    "scrollback_limit {} exceeds maximum {}",
                    scrollback_limit, MAX_SCROLLBACK_LIMIT
                ),
            });
        }

        Ok(Self {
            parser: Parser::new(),
            state: GridState::new(cols as usize, rows as usize, scrollback_limit),
        })
    }

    pub fn feed(&mut self, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        self.parser.advance(&mut self.state, bytes);
    }

    pub fn resize(&mut self, cols: u16, rows: u16) -> Result<(), TerminalError> {
        validate_dimensions(cols, rows)?;
        self.state.resize(cols as usize, rows as usize);
        Ok(())
    }

    pub fn dimensions(&self) -> (u16, u16) {
        (self.state.cols as u16, self.state.rows as u16)
    }

    pub fn cursor(&self) -> (u16, u16) {
        (self.state.cursor_col as u16, self.state.cursor_row as u16)
    }

    pub fn dirty_version(&self) -> u64 {
        self.state.dirty_version
    }

    pub fn scrollback_len(&self) -> usize {
        self.state.scrollback.len()
    }

    pub fn scrollback_limit(&self) -> usize {
        self.state.scrollback_limit
    }

    /// Returns a plain-text snapshot with all ANSI escape sequences stripped,
    /// keeping at most `max_lines` of the most recent non-trailing-blank lines.
    pub fn plain_text_snapshot(&self, max_lines: usize) -> String {
        if max_lines == 0 {
            return String::new();
        }

        let active_screen_rows = self.state.active_screen_row_count();
        let total_lines = self.state.scrollback.len() + active_screen_rows;
        if total_lines == 0 {
            return String::new();
        }

        let skip = total_lines.saturating_sub(max_lines);
        let mut out = Vec::with_capacity(total_lines.min(max_lines));

        let scrollback_len = self.state.scrollback.len();
        if skip < scrollback_len {
            for row in self.state.scrollback.iter().skip(skip) {
                out.push(row_to_trimmed_string(row));
            }
            for row in self.state.screen.iter().take(active_screen_rows) {
                out.push(row_to_trimmed_string(row));
            }
        } else {
            let screen_skip = skip - scrollback_len;
            for row in self
                .state
                .screen
                .iter()
                .take(active_screen_rows)
                .skip(screen_skip)
            {
                out.push(row_to_trimmed_string(row));
            }
        }

        out.join("\n")
    }

    /// Returns the current visible screen rows with run-length encoded styles
    /// for 60fps Canvas incremental rendering.
    pub fn screen_lines(&self) -> Vec<ScreenLine> {
        self.state
            .screen
            .iter()
            .enumerate()
            .map(|(idx, row)| {
                let text = row_to_trimmed_string(row);
                let spans = row_to_spans(row);
                ScreenLine {
                    row: idx as u16,
                    text,
                    spans,
                }
            })
            .collect()
    }
}

pub(crate) fn validate_dimensions(cols: u16, rows: u16) -> Result<(), TerminalError> {
    if cols == 0 || cols > MAX_COLS {
        return Err(TerminalError::InvalidConfig {
            detail: format!("cols {} out of valid range 1..={}", cols, MAX_COLS),
        });
    }
    if rows == 0 || rows > MAX_ROWS {
        return Err(TerminalError::InvalidConfig {
            detail: format!("rows {} out of valid range 1..={}", rows, MAX_ROWS),
        });
    }
    Ok(())
}

struct GridState {
    cols: usize,
    rows: usize,
    scrollback_limit: usize,
    screen: Vec<Vec<Cell>>,
    scrollback: VecDeque<Vec<Cell>>,
    cursor_row: usize,
    cursor_col: usize,
    saved_cursor: (usize, usize),
    pending_wrap: bool,
    current_style: CellStyle,
    dirty_version: u64,
}

impl GridState {
    fn new(cols: usize, rows: usize, scrollback_limit: usize) -> Self {
        let screen = (0..rows).map(|_| vec![Cell::default(); cols]).collect();
        Self {
            cols,
            rows,
            scrollback_limit,
            screen,
            scrollback: VecDeque::new(),
            cursor_row: 0,
            cursor_col: 0,
            saved_cursor: (0, 0),
            pending_wrap: false,
            current_style: CellStyle::default(),
            dirty_version: 0,
        }
    }

    fn bump_dirty(&mut self) {
        self.dirty_version = self.dirty_version.wrapping_add(1);
    }

    fn blank_row(&self) -> Vec<Cell> {
        vec![Cell::default(); self.cols]
    }

    fn active_screen_row_count(&self) -> usize {
        for idx in (0..self.screen.len()).rev() {
            if self.screen[idx].iter().any(|cell| cell.ch != ' ') {
                return idx + 1;
            }
        }
        0
    }

    fn push_scrollback(&mut self, row: Vec<Cell>) {
        if self.scrollback_limit == 0 {
            return;
        }
        if self.scrollback.len() >= self.scrollback_limit {
            self.scrollback.pop_front();
        }
        self.scrollback.push_back(row);
    }

    fn scroll_up_one(&mut self) {
        if self.rows == 0 {
            return;
        }
        let evicted = self.screen.remove(0);
        self.push_scrollback(evicted);
        self.screen.push(self.blank_row());
    }

    fn scroll_down_one(&mut self) {
        if self.rows == 0 {
            return;
        }
        self.screen.pop();
        self.screen.insert(0, self.blank_row());
    }

    fn line_feed(&mut self) {
        if self.cursor_row + 1 >= self.rows {
            self.scroll_up_one();
        } else {
            self.cursor_row += 1;
        }
    }

    fn resize(&mut self, new_cols: usize, new_rows: usize) {
        if self.cols == new_cols && self.rows == new_rows {
            return;
        }

        for row in &mut self.screen {
            row.resize(new_cols, Cell::default());
        }

        if new_rows < self.rows {
            let overflow_above = (self.cursor_row + 1).saturating_sub(new_rows);
            for _ in 0..overflow_above {
                if !self.screen.is_empty() {
                    let evicted = self.screen.remove(0);
                    self.push_scrollback(evicted);
                }
            }
            self.screen.truncate(new_rows);
            self.cursor_row = self.cursor_row.saturating_sub(overflow_above);
        } else if new_rows > self.rows {
            let add_count = new_rows - self.rows;
            for _ in 0..add_count {
                self.screen.push(vec![Cell::default(); new_cols]);
            }
        }

        self.cols = new_cols;
        self.rows = new_rows;
        self.cursor_row = self.cursor_row.min(self.rows - 1);
        self.cursor_col = self.cursor_col.min(self.cols - 1);
        self.saved_cursor = (
            self.saved_cursor.0.min(self.rows - 1),
            self.saved_cursor.1.min(self.cols - 1),
        );
        self.pending_wrap = false;
        self.bump_dirty();
    }

    fn reset(&mut self) {
        for row in &mut self.screen {
            row.fill(Cell::default());
        }
        self.cursor_row = 0;
        self.cursor_col = 0;
        self.saved_cursor = (0, 0);
        self.pending_wrap = false;
        self.current_style = CellStyle::default();
        self.bump_dirty();
    }

    fn clear_display(&mut self, mode: u16) {
        let blank = Cell {
            ch: ' ',
            style: self.current_style,
        };
        match mode {
            0 => {
                for c in self.cursor_col..self.cols {
                    self.screen[self.cursor_row][c] = blank;
                }
                for r in (self.cursor_row + 1)..self.rows {
                    self.screen[r].fill(blank);
                }
            }
            1 => {
                for r in 0..self.cursor_row {
                    self.screen[r].fill(blank);
                }
                for c in 0..=self.cursor_col.min(self.cols - 1) {
                    self.screen[self.cursor_row][c] = blank;
                }
            }
            2 => {
                for r in 0..self.rows {
                    self.screen[r].fill(blank);
                }
            }
            3 => {
                for r in 0..self.rows {
                    self.screen[r].fill(blank);
                }
                self.scrollback.clear();
            }
            _ => {}
        }
        self.bump_dirty();
    }

    fn clear_line(&mut self, mode: u16) {
        let blank = Cell {
            ch: ' ',
            style: self.current_style,
        };
        match mode {
            0 => {
                for c in self.cursor_col..self.cols {
                    self.screen[self.cursor_row][c] = blank;
                }
            }
            1 => {
                for c in 0..=self.cursor_col.min(self.cols - 1) {
                    self.screen[self.cursor_row][c] = blank;
                }
            }
            2 => {
                self.screen[self.cursor_row].fill(blank);
            }
            _ => {}
        }
        self.bump_dirty();
    }

    fn apply_sgr(&mut self, params: &Params) {
        if params.is_empty() {
            self.current_style = CellStyle::default();
            return;
        }

        let mut iter = params.iter();
        while let Some(param) = iter.next() {
            let code = param.first().copied().unwrap_or(0);
            match code {
                0 => self.current_style = CellStyle::default(),
                1 => self.current_style.bold = true,
                3 => self.current_style.italic = true,
                4 => self.current_style.underline = true,
                7 => self.current_style.inverse = true,
                22 => self.current_style.bold = false,
                23 => self.current_style.italic = false,
                24 => self.current_style.underline = false,
                27 => self.current_style.inverse = false,
                30..=37 => self.current_style.fg = TerminalColor::Indexed((code - 30) as u8),
                38 => {
                    if let Some(color) = parse_extended_color(param, &mut iter) {
                        self.current_style.fg = color;
                    }
                }
                39 => self.current_style.fg = TerminalColor::Default,
                40..=47 => self.current_style.bg = TerminalColor::Indexed((code - 40) as u8),
                48 => {
                    if let Some(color) = parse_extended_color(param, &mut iter) {
                        self.current_style.bg = color;
                    }
                }
                49 => self.current_style.bg = TerminalColor::Default,
                90..=97 => self.current_style.fg = TerminalColor::Indexed((8 + (code - 90)) as u8),
                100..=107 => {
                    self.current_style.bg = TerminalColor::Indexed((8 + (code - 100)) as u8);
                }
                _ => {}
            }
        }
    }
}

fn parse_extended_color<'a>(
    param: &[u16],
    iter: &mut impl Iterator<Item = &'a [u16]>,
) -> Option<TerminalColor> {
    if param.len() >= 3 {
        match param[1] {
            5 => return Some(TerminalColor::Indexed((param[2] & 0xFF) as u8)),
            2 if param.len() >= 6 => {
                return Some(TerminalColor::Rgb {
                    r: (param[3] & 0xFF) as u8,
                    g: (param[4] & 0xFF) as u8,
                    b: (param[5] & 0xFF) as u8,
                });
            }
            2 if param.len() == 5 => {
                return Some(TerminalColor::Rgb {
                    r: (param[2] & 0xFF) as u8,
                    g: (param[3] & 0xFF) as u8,
                    b: (param[4] & 0xFF) as u8,
                });
            }
            _ => return None,
        }
    }

    let mode = iter.next()?.first().copied().unwrap_or(0);
    match mode {
        5 => {
            let idx = iter.next()?.first().copied().unwrap_or(0);
            Some(TerminalColor::Indexed((idx & 0xFF) as u8))
        }
        2 => {
            let r = iter.next()?.first().copied().unwrap_or(0);
            let g = iter.next()?.first().copied().unwrap_or(0);
            let b = iter.next()?.first().copied().unwrap_or(0);
            Some(TerminalColor::Rgb {
                r: (r & 0xFF) as u8,
                g: (g & 0xFF) as u8,
                b: (b & 0xFF) as u8,
            })
        }
        _ => None,
    }
}

fn csi_param(params: &Params, idx: usize, default: u16) -> u16 {
    params
        .iter()
        .nth(idx)
        .and_then(|slice| slice.first().copied())
        .unwrap_or(default)
}

fn csi_param_nonzero(params: &Params, idx: usize, default: usize) -> usize {
    let val = csi_param(params, idx, 0) as usize;
    if val == 0 {
        default
    } else {
        val
    }
}

impl Perform for GridState {
    fn print(&mut self, c: char) {
        if c.is_control() {
            return;
        }
        if self.pending_wrap {
            self.pending_wrap = false;
            self.cursor_col = 0;
            self.line_feed();
        }
        self.screen[self.cursor_row][self.cursor_col] = Cell {
            ch: c,
            style: self.current_style,
        };
        if self.cursor_col + 1 >= self.cols {
            self.pending_wrap = true;
        } else {
            self.cursor_col += 1;
        }
        self.bump_dirty();
    }

    fn execute(&mut self, byte: u8) {
        match byte {
            b'\r' => {
                self.cursor_col = 0;
                self.pending_wrap = false;
                self.bump_dirty();
            }
            b'\n' | 0x0B | 0x0C => {
                self.cursor_col = 0;
                self.pending_wrap = false;
                self.line_feed();
                self.bump_dirty();
            }
            b'\t' => {
                let next_tab = ((self.cursor_col / 8) + 1) * 8;
                self.cursor_col = next_tab.min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            0x08 => {
                self.cursor_col = self.cursor_col.saturating_sub(1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            0x07 => {}
            _ => {}
        }
    }

    fn hook(&mut self, _params: &Params, _intermediates: &[u8], _ignore: bool, _action: char) {}

    fn put(&mut self, _byte: u8) {}

    fn unhook(&mut self) {}

    fn osc_dispatch(&mut self, _params: &[&[u8]], _bell_terminated: bool) {}

    fn csi_dispatch(&mut self, params: &Params, _intermediates: &[u8], ignore: bool, action: char) {
        if ignore {
            return;
        }
        match action {
            'A' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_row = self.cursor_row.saturating_sub(n);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'B' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_row = (self.cursor_row + n).min(self.rows - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'C' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_col = (self.cursor_col + n).min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'D' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_col = self.cursor_col.saturating_sub(n);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'E' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_row = (self.cursor_row + n).min(self.rows - 1);
                self.cursor_col = 0;
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'F' => {
                let n = csi_param_nonzero(params, 0, 1);
                self.cursor_row = self.cursor_row.saturating_sub(n);
                self.cursor_col = 0;
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'G' => {
                let col = csi_param_nonzero(params, 0, 1).saturating_sub(1);
                self.cursor_col = col.min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'd' => {
                let row = csi_param_nonzero(params, 0, 1).saturating_sub(1);
                self.cursor_row = row.min(self.rows - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'H' | 'f' => {
                let row = csi_param_nonzero(params, 0, 1).saturating_sub(1);
                let col = csi_param_nonzero(params, 1, 1).saturating_sub(1);
                self.cursor_row = row.min(self.rows - 1);
                self.cursor_col = col.min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'J' => {
                let mode = csi_param(params, 0, 0);
                self.clear_display(mode);
            }
            'K' => {
                let mode = csi_param(params, 0, 0);
                self.clear_line(mode);
            }
            'X' => {
                let n = csi_param_nonzero(params, 0, 1);
                let end = (self.cursor_col + n).min(self.cols);
                let blank = Cell {
                    ch: ' ',
                    style: self.current_style,
                };
                for c in self.cursor_col..end {
                    self.screen[self.cursor_row][c] = blank;
                }
                self.bump_dirty();
            }
            'P' => {
                let n = csi_param_nonzero(params, 0, 1).min(self.cols - self.cursor_col);
                let row = &mut self.screen[self.cursor_row];
                row.drain(self.cursor_col..(self.cursor_col + n));
                row.resize(self.cols, Cell::default());
                self.bump_dirty();
            }
            '@' => {
                let n = csi_param_nonzero(params, 0, 1).min(self.cols - self.cursor_col);
                let row = &mut self.screen[self.cursor_row];
                let blank = Cell {
                    ch: ' ',
                    style: self.current_style,
                };
                for _ in 0..n {
                    row.insert(self.cursor_col, blank);
                }
                row.truncate(self.cols);
                self.bump_dirty();
            }
            's' => {
                self.saved_cursor = (self.cursor_row, self.cursor_col);
            }
            'u' => {
                self.cursor_row = self.saved_cursor.0.min(self.rows - 1);
                self.cursor_col = self.saved_cursor.1.min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            'm' => {
                self.apply_sgr(params);
            }
            _ => {}
        }
    }

    fn esc_dispatch(&mut self, intermediates: &[u8], ignore: bool, byte: u8) {
        if ignore || !intermediates.is_empty() {
            return;
        }
        match byte {
            b'7' => {
                self.saved_cursor = (self.cursor_row, self.cursor_col);
            }
            b'8' => {
                self.cursor_row = self.saved_cursor.0.min(self.rows - 1);
                self.cursor_col = self.saved_cursor.1.min(self.cols - 1);
                self.pending_wrap = false;
                self.bump_dirty();
            }
            b'D' => {
                self.pending_wrap = false;
                self.line_feed();
                self.bump_dirty();
            }
            b'E' => {
                self.cursor_col = 0;
                self.pending_wrap = false;
                self.line_feed();
                self.bump_dirty();
            }
            b'M' => {
                self.pending_wrap = false;
                if self.cursor_row == 0 {
                    self.scroll_down_one();
                } else {
                    self.cursor_row -= 1;
                }
                self.bump_dirty();
            }
            b'c' => {
                self.reset();
            }
            _ => {}
        }
    }
}

fn row_to_trimmed_string(row: &[Cell]) -> String {
    let end = row
        .iter()
        .rposition(|cell| cell.ch != ' ')
        .map(|idx| idx + 1)
        .unwrap_or(0);
    let mut s = String::with_capacity(end);
    for cell in &row[..end] {
        s.push(cell.ch);
    }
    s
}

fn row_to_spans(row: &[Cell]) -> Vec<ScreenSpan> {
    let default_style = CellStyle::default();
    let end = row
        .iter()
        .rposition(|cell| cell.ch != ' ' || cell.style != default_style)
        .map(|idx| idx + 1)
        .unwrap_or(0);

    let mut spans: Vec<ScreenSpan> = Vec::new();
    for cell in &row[..end] {
        if let Some(last) = spans.last_mut() {
            if last.fg == cell.style.fg
                && last.bg == cell.style.bg
                && last.bold == cell.style.bold
                && last.italic == cell.style.italic
                && last.underline == cell.style.underline
                && last.inverse == cell.style.inverse
            {
                last.text.push(cell.ch);
                continue;
            }
        }
        let mut text = String::new();
        text.push(cell.ch);
        spans.push(ScreenSpan {
            text,
            fg: cell.style.fg,
            bg: cell.style.bg,
            bold: cell.style.bold,
            italic: cell.style.italic,
            underline: cell.style.underline,
            inverse: cell.style.inverse,
        });
    }
    spans
}
