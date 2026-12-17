use std::io::{self, IsTerminal, Stdout, Write};

use crossterm::{
    cursor::{Hide, MoveTo, Show},
    event::{self, Event, KeyCode, KeyEventKind, KeyModifiers},
    execute, queue,
    style::{Attribute, Print, SetAttribute},
    terminal::{self, Clear, ClearType, EnterAlternateScreen, LeaveAlternateScreen},
};
use unicode_width::UnicodeWidthChar;

use crate::picker::{Direction, Group, Pane, Picker, Target};

pub(crate) fn pick(picker: &mut Picker) -> io::Result<Option<Target>> {
    let mut screen = Screen::open()?;
    let mut top = 0;
    loop {
        draw(&mut screen.0, picker, &mut top)?;
        match event::read()? {
            Event::Resize(..) => {}
            Event::Key(key) if key.kind != KeyEventKind::Release => {
                let ctrl = key.modifiers.contains(KeyModifiers::CONTROL);
                match key.code {
                    KeyCode::Esc => return Ok(None),
                    KeyCode::Char('c') if ctrl => return Ok(None),
                    KeyCode::Enter => {
                        if let Some(target) = picker.target() {
                            return Ok(Some(target));
                        }
                    }
                    KeyCode::BackTab => picker.move_project(Direction::Previous),
                    KeyCode::Tab if key.modifiers.contains(KeyModifiers::SHIFT) => {
                        picker.move_project(Direction::Previous)
                    }
                    KeyCode::Tab => picker.move_project(Direction::Next),
                    KeyCode::Up => picker.move_pane(Direction::Previous),
                    KeyCode::Down => picker.move_pane(Direction::Next),
                    KeyCode::Char('p') if ctrl => picker.move_pane(Direction::Previous),
                    KeyCode::Char('n') if ctrl => picker.move_pane(Direction::Next),
                    _ => continue,
                }
            }
            _ => continue,
        }
    }
}

struct Screen(Stdout);

impl Screen {
    fn open() -> io::Result<Self> {
        let output = io::stdout();
        if !output.is_terminal() {
            return Err(io::Error::other("popup requires a terminal"));
        }
        terminal::enable_raw_mode()?;
        let mut screen = Self(output);
        execute!(screen.0, EnterAlternateScreen, Hide)?;
        Ok(screen)
    }
}

impl Drop for Screen {
    fn drop(&mut self) {
        let _ = execute!(
            self.0,
            SetAttribute(Attribute::Reset),
            LeaveAlternateScreen,
            Show
        );
        let _ = terminal::disable_raw_mode();
    }
}

enum Row<'a> {
    Gap,
    Project(&'a Group),
    Window(&'a Pane),
    Pane(&'a Pane, bool),
}

fn draw(output: &mut Stdout, picker: &Picker, top: &mut usize) -> io::Result<()> {
    let (columns, height) = terminal::size()?;
    // Leave the last column unused to avoid triggering terminal auto-wrap.
    let inset = u16::from(columns >= 20);
    let width = usize::from(columns.saturating_sub(1 + 2 * inset));
    let spacious = height >= 10;
    let body_start = u16::from(height > 2) + u16::from(spacious);
    let footer = height >= 5;
    let body_rows = usize::from(height - body_start - u16::from(footer));
    queue!(output, Clear(ClearType::All))?;
    if body_start > 0 {
        line(
            output,
            (inset, 0),
            width,
            "Switch pane",
            Some(Attribute::Bold),
        )?;
    }
    if footer {
        let hints = "Tab/⇧Tab project · ↑↓ pane · Enter focus · Esc close";
        let hints = if text_width(hints) <= width {
            hints
        } else {
            "Tab · ↑↓ · ↵ · Esc"
        };
        line(
            output,
            (inset, height - 1),
            width,
            hints,
            Some(Attribute::Dim),
        )?;
    }
    if let Some((group, pane)) = picker.selection().filter(|_| body_rows > 0) {
        let mut rows = Vec::new();
        let mut selected = 0;
        let mut headings = 0;
        for (group_index, project) in picker.groups().iter().enumerate() {
            if spacious && group_index > 0 {
                rows.push(Row::Gap);
            }
            rows.push(Row::Project(project));
            let mut pane_index = 0;
            for window in project
                .panes
                .chunk_by(|a, b| a.target.window == b.target.window)
            {
                let split = window[0].window_panes > 1;
                if split {
                    rows.push(Row::Window(&window[0]));
                }
                for (index, entry) in window.iter().enumerate() {
                    if (group_index, pane_index) == (group, pane) {
                        selected = rows.len();
                        headings = usize::from(pane_index == 0) + usize::from(split && index == 0);
                    }
                    rows.push(Row::Pane(entry, split));
                    pane_index += 1;
                }
            }
        }
        // Keep headings above their first pane when they fit.
        let anchor = selected - headings.min(body_rows - 1);
        *top = (*top)
            .clamp((selected + 1).saturating_sub(body_rows), anchor)
            .min(rows.len().saturating_sub(body_rows));
        for (row, (index, entry)) in rows
            .into_iter()
            .enumerate()
            .skip(*top)
            .take(body_rows)
            .enumerate()
        {
            let position = (inset, body_start + row as u16);
            match entry {
                Row::Gap => {}
                Row::Project(group) => {
                    line(
                        output,
                        position,
                        width,
                        &group.label(),
                        Some(Attribute::Bold),
                    )?;
                }
                Row::Window(pane) => {
                    let title = format!(
                        "  {}{}  {}",
                        pane.window_index, pane.window_flags, pane.window_name
                    );
                    line(output, position, width, &title, Some(Attribute::Bold))?;
                }
                Row::Pane(pane, split) => {
                    let selected = index == selected;
                    let text = pane_line(pane, width, selected, split);
                    line(
                        output,
                        position,
                        width,
                        &text,
                        selected.then_some(Attribute::Reverse),
                    )?;
                }
            }
        }
    } else if body_rows > 0 {
        let message = if footer {
            "No live panes"
        } else {
            "No live panes · Esc close"
        };
        line(output, (inset, body_start), width, message, None)?;
    }
    output.flush()
}

fn pane_line(pane: &Pane, width: usize, selected: bool, split: bool) -> String {
    let marker = if selected { "› " } else { "  " };
    let indent = if split { "   " } else { "" };
    let flags = if split { "" } else { &pane.window_flags };
    let prefix = format!(
        "{indent}{marker}{}.{}{flags}  ",
        pane.window_index, pane.pane_index
    );
    let kind = if pane.agent { "Agent" } else { "Term" };
    let unread = if pane.unread { " ●" } else { "" };
    let kind = format!("  {kind}{unread}");
    let detail = match pane.state {
        Some(state) => format!("{kind} [{state}]"),
        None => kind.clone(),
    };
    let width = width.saturating_sub(text_width(&prefix));
    let fits = |suffix: &str| text_width(suffix) + 4 <= width;
    let suffix = if fits(&detail) {
        &detail
    } else if fits(&kind) {
        &kind
    } else if fits(unread) {
        unread
    } else {
        ""
    };
    let title_width = width.saturating_sub(text_width(suffix));
    let mut text = format!("{prefix}{}{suffix}", clip(&pane.label, title_width));
    if fits(&detail) && !pane.topic.is_empty() {
        text.push_str(" · ");
        text.push_str(&pane.topic);
    }
    text
}

fn line(
    output: &mut Stdout,
    (x, y): (u16, u16),
    width: usize,
    text: &str,
    attribute: Option<Attribute>,
) -> io::Result<()> {
    let text = clip(text, width);
    queue!(output, MoveTo(x, y))?;
    if let Some(attribute) = attribute {
        queue!(output, SetAttribute(attribute))?;
    }
    queue!(output, Print(&text))?;
    if attribute == Some(Attribute::Reverse) {
        queue!(output, Print(" ".repeat(width - text_width(&text))))?;
    }
    if attribute.is_some() {
        queue!(output, SetAttribute(Attribute::Reset))?;
    }
    Ok(())
}

pub(crate) fn safe_text(text: &str) -> String {
    text.chars().map(safe_char).collect()
}

fn safe_char(ch: char) -> char {
    if ch.is_control()
        || matches!(ch, '\u{061c}' | '\u{200e}'..='\u{200f}' | '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
    {
        '�'
    } else {
        ch
    }
}

fn clip(text: &str, width: usize) -> String {
    let mut used = 0;
    text.chars()
        .map(safe_char)
        .take_while(|ch| {
            used += cell_width(*ch);
            used <= width
        })
        .collect()
}

fn text_width(text: &str) -> usize {
    text.chars().map(cell_width).sum()
}

fn cell_width(ch: char) -> usize {
    // Emoji presentation and keycap marks can widen the preceding cell.
    if matches!(ch, '\u{fe0f}' | '\u{20e3}') {
        1
    } else {
        ch.width().unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn labels_cannot_emit_terminal_controls_or_exceed_the_line_width() {
        assert_eq!(clip("a\x1b\n\t\u{202e}界z", 7), "a����界");
        assert_eq!(clip("ab界", 3), "ab");
        assert_eq!(clip("♥\u{fe0f}ab", 3), "♥\u{fe0f}a");
    }
}
