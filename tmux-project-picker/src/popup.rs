use std::io::{self, IsTerminal, Stdout, Write};

use crossterm::{
    cursor::{Hide, MoveTo, Show},
    event::{self, Event, KeyCode, KeyEventKind, KeyModifiers},
    execute, queue,
    style::{Attribute, Print, SetAttribute},
    terminal::{self, Clear, ClearType, EnterAlternateScreen, LeaveAlternateScreen},
};
use unicode_width::UnicodeWidthChar;

use crate::picker::{Direction, Picker, Target};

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

fn draw(output: &mut Stdout, picker: &Picker, top: &mut usize) -> io::Result<()> {
    let (columns, height) = terminal::size()?;
    // Leave the last column unused to avoid triggering terminal auto-wrap.
    let width = usize::from(columns.saturating_sub(1));
    queue!(output, Clear(ClearType::All))?;
    if let Some((group, pane)) = picker.selection() {
        let groups = picker.groups();
        let selected = groups[..group]
            .iter()
            .map(|group| 1 + group.panes.len())
            .sum::<usize>()
            + 1
            + pane;
        let header_rows = u16::from(height > 2);
        if header_rows != 0 {
            line(
                output,
                0,
                width,
                &format!(
                    "{}  [{}/{}]   Tab project · ↑↓ pane · Enter focus · Esc close",
                    groups[group].label(),
                    group + 1,
                    groups.len()
                ),
                false,
            )?;
        }
        let body_rows = usize::from(height - header_rows);
        if body_rows > 0 {
            // Prefer showing the group header when there is room above the selection.
            let anchor = selected - usize::from(pane == 0 && body_rows > 1);
            let last_top = groups
                .iter()
                .map(|group| 1 + group.panes.len())
                .sum::<usize>()
                .saturating_sub(body_rows);
            *top = (*top)
                .clamp((selected + 1).saturating_sub(body_rows), anchor)
                .min(last_top);
            let rows = groups
                .iter()
                .flat_map(|group| {
                    std::iter::once((group, None))
                        .chain(group.panes.iter().map(move |pane| (group, Some(pane))))
                })
                .enumerate()
                .skip(*top)
                .take(body_rows);
            for (row, (index, (group, pane))) in rows.enumerate() {
                let y = header_rows + row as u16;
                if let Some(pane) = pane {
                    let current = index == selected;
                    let marker = if current { '>' } else { ' ' };
                    let kind = if pane.agent { "Agent" } else { "Term" };
                    line(
                        output,
                        y,
                        width,
                        &format!(
                            "{marker} {}.{} {kind:<5} {}",
                            pane.window_index, pane.pane_index, pane.label
                        ),
                        current,
                    )?;
                } else {
                    line(output, y, width, &group.label(), false)?;
                }
            }
        }
    } else if height > 0 {
        line(output, 0, width, "No live panes · Esc close", false)?;
    }
    output.flush()
}

fn line(output: &mut Stdout, y: u16, width: usize, text: &str, selected: bool) -> io::Result<()> {
    queue!(output, MoveTo(0, y))?;
    if selected {
        queue!(output, SetAttribute(Attribute::Reverse))?;
    }
    queue!(output, Print(clip(text, width)))?;
    if selected {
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
            // Emoji presentation and keycap marks can widen the preceding cell.
            used += if matches!(ch, '\u{fe0f}' | '\u{20e3}') {
                1
            } else {
                ch.width().unwrap_or(0)
            };
            used <= width
        })
        .collect()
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
