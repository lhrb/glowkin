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
    Pane(&'a Pane),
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
        let groups = picker.groups();
        let group_size = |group: &Group| 1 + group.panes.len() + usize::from(spacious);
        let selected = groups[..group].iter().map(group_size).sum::<usize>() + 1 + pane;
        let total_rows = groups.iter().map(group_size).sum::<usize>() - usize::from(spacious);
        // Keep the project heading above its first pane when both fit.
        let anchor = selected - usize::from(pane == 0 && body_rows > 1);
        *top = (*top)
            .clamp((selected + 1).saturating_sub(body_rows), anchor)
            .min(total_rows.saturating_sub(body_rows));
        let rows = groups.iter().enumerate().flat_map(|(index, group)| {
            (spacious && index > 0)
                .then_some(Row::Gap)
                .into_iter()
                .chain(std::iter::once(Row::Project(group)))
                .chain(group.panes.iter().map(Row::Pane))
        });
        for (row, (index, entry)) in rows.enumerate().skip(*top).take(body_rows).enumerate() {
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
                Row::Pane(pane) => {
                    let selected = index == selected;
                    let text = pane_line(pane, width, selected);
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

fn pane_line(pane: &Pane, width: usize, selected: bool) -> String {
    let marker = if selected { "› " } else { "  " };
    let kind = if pane.agent { "Agent" } else { "Term" };
    let detail = format!("{kind}  {}.{}", pane.window_index, pane.pane_index);
    let title_width = width.saturating_sub(2 + detail.len() + 2);
    if title_width < 12 {
        return format!("{marker}{}", pane.label);
    }
    let title = clip(&pane.label, title_width);
    let gap = width - 2 - text_width(&title) - detail.len();
    format!("{marker}{title}{:gap$}{detail}", "")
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
