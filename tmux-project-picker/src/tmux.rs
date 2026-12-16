use std::{ffi::OsString, io, os::unix::ffi::OsStringExt, path::PathBuf, process::Command};

use crate::picker::{Pane, Target};

// A trailing tab lets the same decoder read every field. Option loops read
// pane-local values without falling back to window or global options.
const INVENTORY: &str = concat!(
    "#{pane_dead}\t#{window_id}\t#{pane_id}\t#{window_index}\t#{pane_index}\t#{pane_active}\t",
    "#{q:pane_current_path}\t#{q:pane_current_command}\t",
    "#{?#{==:#{automatic-rename},0},#{q:window_name},}\t",
    "#{O/p:#{?#{==:#{option_name},@glowkin-chat},#{q:option_value},}}\t",
    "#{O/p:#{?#{==:#{option_name},@glowkin-name},#{q:option_value},}}\t",
    "#{O/p:#{?#{==:#{option_name},@glowkin-project-picker-visit},#{q:option_value},}}\t",
);

pub(crate) struct Tmux {
    socket: PathBuf,
    session: u32,
}

impl Tmux {
    pub fn new(socket: PathBuf, session: u32) -> Self {
        Self { socket, session }
    }

    pub fn panes(&self) -> io::Result<Vec<Pane>> {
        let session = format!("${}", self.session);
        let output = self.run(&["list-panes", "-s", "-t", &session, "-F", INVENTORY])?;
        parse_inventory(&output).ok_or_else(|| io::Error::other("malformed tmux pane inventory"))
    }

    pub fn focus(&self, target: Target) -> io::Result<()> {
        let window = format!("${}:@{}", self.session, target.window);
        let pane = format!("{window}.%{}", target.pane);
        self.run(&[
            "select-pane",
            "-t",
            &pane,
            ";",
            "select-window",
            "-t",
            &window,
        ])?;
        Ok(())
    }

    fn run(&self, args: &[&str]) -> io::Result<Vec<u8>> {
        let output = Command::new("tmux")
            .arg("-S")
            .arg(&self.socket)
            .args(args)
            .output()?;
        if !output.status.success() {
            return Err(io::Error::other(format!(
                "tmux {}: {} ({})",
                args[0],
                String::from_utf8_lossy(&output.stderr).trim(),
                output.status
            )));
        }
        Ok(output.stdout)
    }
}

pub(crate) fn parse_id(bytes: &[u8], prefix: u8) -> Option<u32> {
    let digits = bytes.strip_prefix(&[prefix])?;
    digits
        .iter()
        .all(u8::is_ascii_digit)
        .then(|| number(digits))
        .flatten()
}

fn number<T: std::str::FromStr>(bytes: &[u8]) -> Option<T> {
    std::str::from_utf8(bytes).ok()?.parse().ok()
}

fn parse_inventory(mut input: &[u8]) -> Option<Vec<Pane>> {
    let mut panes = Vec::new();
    while !input.is_empty() {
        let mut fields = std::array::from_fn(|_| Vec::new());
        for field in &mut fields {
            *field = read_quoted_field(&mut input)?;
        }
        input = input.strip_prefix(b"\n")?;
        let [
            dead,
            window,
            pane,
            window_index,
            pane_index,
            active,
            cwd,
            command,
            window_name,
            chat,
            name,
            visit,
        ] = fields;
        match dead.as_slice() {
            b"1" => continue,
            b"0" => {}
            _ => return None,
        }
        let name = String::from_utf8_lossy(&name);
        let named = !name.trim().is_empty();
        let agent = named
            || command == b"pi"
            || chat
                .strip_prefix(b"active:")
                .is_some_and(|id| !id.is_empty());
        let label = if named {
            name.into_owned()
        } else if agent {
            "Pi".into()
        } else if !window_name.is_empty() {
            String::from_utf8_lossy(&window_name).into_owned()
        } else if command.is_empty() {
            "Terminal".into()
        } else {
            String::from_utf8_lossy(&command).into_owned()
        };
        panes.push(Pane {
            target: Target {
                window: parse_id(&window, b'@')?,
                pane: parse_id(&pane, b'%')?,
            },
            window_index: number(&window_index)?,
            pane_index: number(&pane_index)?,
            cwd: OsString::from_vec(cwd).into(),
            label,
            agent,
            active: match active.as_slice() {
                b"1" => true,
                b"0" => false,
                _ => return None,
            },
            visit: number(&visit).unwrap_or(0),
        });
    }
    Some(panes)
}

fn read_quoted_field(input: &mut &[u8]) -> Option<Vec<u8>> {
    let mut field = Vec::new();
    while let Some((&byte, rest)) = input.split_first() {
        *input = rest;
        match byte {
            b'\t' => return Some(field),
            b'\n' => return None,
            b'\\' => {
                // q prefixes shell specials, including literal tabs and newlines.
                let (&escaped, rest) = input.split_first()?;
                *input = rest;
                field.push(escaped);
            }
            _ => field.push(byte),
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn inventory_decodes_tmux_quoting_and_omits_dead_panes() {
        let panes = parse_inventory(
            b"0\t@2\t%4\t1\t0\t1\t/home/user/workspace/a\\\tb\\\n\\\\c/\xff\tnode\t\tactive:id\tPip\\ name\t120\t\n\
              1\t@2\t%5\t1\t1\t0\t\t\t\t\tOld\t900\t\n\
              0\t@3\t%6\t2\t0\t1\t/tmp\tzsh\tTask\\ log\texited:id\t\t\t\n\
              0\t@3\t%7\t2\t1\t0\t/tmp\tpi\tTask\\ log\t\t\tinvalid\t\n\
              0\t@4\t%8\t3\t0\t1\t/tmp\tnode\t\tactive:id\t\t-5\t\n\
              0\t@4\t%9\t3\t1\t0\t/tmp\tfish\t\t\t\t\t\n",
        ).unwrap();
        assert_eq!(
            panes
                .iter()
                .map(|pane| (
                    pane.target.pane,
                    pane.label.as_str(),
                    pane.agent,
                    pane.visit
                ))
                .collect::<Vec<_>>(),
            [
                (4, "Pip name", true, 120),
                (6, "Task log", false, 0),
                (7, "Pi", true, 0),
                (8, "Pi", true, -5),
                (9, "fish", false, 0),
            ]
        );
        assert_eq!(
            panes[0].cwd.as_os_str().as_encoded_bytes(),
            b"/home/user/workspace/a\tb\n\\c/\xff"
        );
    }
}
