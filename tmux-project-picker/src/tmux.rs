use std::{
    collections::HashMap, ffi::OsString, io, os::unix::ffi::OsStringExt, path::PathBuf,
    process::Command,
};

use crate::picker::{Pane, Target};

const SNAPSHOT: &str = "#{T:#{l:%s}}\t#{q:@glowkin-pi-signals}\t#{q:@glowkin-pi-topics}\t";

// A trailing tab lets the same decoder read every field. Option loops read
// pane-local values without falling back to window or global options.
const INVENTORY: &str = concat!(
    "#{pane_dead}\t#{window_id}\t#{pane_id}\t#{window_index}\t#{pane_index}\t#{pane_active}\t",
    "#{q:pane_current_path}\t#{q:pane_current_command}\t",
    "#{q:window_name}\t#{q:window_flags}\t#{window_panes}\t#{automatic-rename}\t",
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
        let output = self.run(&[
            "display-message",
            "-p",
            "-t",
            &session,
            SNAPSHOT,
            ";",
            "list-panes",
            "-s",
            "-t",
            &session,
            "-F",
            INVENTORY,
        ])?;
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

#[derive(Clone, Copy, Default)]
struct PaneSignal<'a> {
    state: Option<&'static str>,
    unread: bool,
    topic: &'a str,
}

fn pane_signals<'a>(
    now: u64,
    signals: &'a str,
    topics: &'a str,
) -> HashMap<&'a str, PaneSignal<'a>> {
    let mut panes = HashMap::<_, PaneSignal>::new();
    let Some((expiry, snapshot)) = signals.split_once('|') else {
        return panes;
    };
    if !expiry.parse::<u64>().is_ok_and(|expiry| expiry > now) {
        return panes;
    }
    // State and event-token records end at the last pipe; unread markers follow it.
    let Some((states, unread)) = snapshot.rsplit_once('|') else {
        return panes;
    };
    for (pane, state) in states
        .split('|')
        .filter_map(|record| record.split_once(':'))
    {
        let state = match state {
            "permission" => "permission",
            "needs_input" => "needs input",
            "busy" => "busy",
            "done" => "done",
            "idle" => "idle",
            _ => continue,
        };
        panes.entry(pane).or_default().state = Some(state);
    }
    for pane in unread
        .strip_prefix('+')
        .unwrap_or_default()
        .split('+')
        .filter_map(|marker| marker.strip_suffix('_'))
    {
        panes.entry(pane).or_default().unread = true;
    }
    for (pane, topic) in topics
        .split('|')
        .filter_map(|record| record.split_once('_'))
    {
        panes.entry(pane).or_default().topic = topic;
    }
    panes
}

fn parse_inventory(mut input: &[u8]) -> Option<Vec<Pane>> {
    let now = number(&read_quoted_field(&mut input)?);
    let signals = read_quoted_field(&mut input)?;
    let topics = read_quoted_field(&mut input)?;
    input = input.strip_prefix(b"\n")?;
    let signals = String::from_utf8_lossy(&signals);
    let topics = String::from_utf8_lossy(&topics);
    let signals = now.map_or_else(HashMap::new, |now| pane_signals(now, &signals, &topics));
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
            window_flags,
            window_panes,
            automatic_rename,
            chat,
            name,
            visit,
        ] = fields;
        match dead.as_slice() {
            b"1" => continue,
            b"0" => {}
            _ => return None,
        }
        let signal = signals
            .get(str::from_utf8(&pane).ok()?)
            .copied()
            .unwrap_or_default();
        let window_name = String::from_utf8_lossy(&window_name).into_owned();
        let window_panes = number(&window_panes)?;
        let name = String::from_utf8_lossy(&name);
        let named = !name.trim().is_empty();
        let agent = named
            || signal.state.is_some()
            || command == b"pi"
            || chat
                .strip_prefix(b"active:")
                .is_some_and(|id| !id.is_empty());
        let label = if named {
            name.into_owned()
        } else if agent {
            "Pi".into()
        } else if window_panes == 1 && automatic_rename == b"0" && !window_name.is_empty() {
            window_name.clone()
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
            window_name,
            window_flags: String::from_utf8_lossy(&window_flags).into_owned(),
            window_panes,
            state: signal.state,
            unread: signal.unread,
            topic: signal.topic.into(),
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

    const ROWS: &[u8] = b"0\t@2\t%4\t1\t0\t1\t/home/user/workspace/a\\\tb\\\n\\\\c/\xff\tnode\tAuto\\ name\t\\*Z\t2\t1\tactive:id\tPip\\ name\t120\t\n\
        1\t@2\t%5\t1\t1\t0\t\t\tAuto\\ name\t\\*Z\t2\t1\t\tOld\t900\t\n\
        0\t@3\t%6\t2\t0\t1\t/tmp\tzsh\tTask\\ log\t-\t2\t0\texited:id\t\t\t\n\
        0\t@3\t%7\t2\t1\t0\t/tmp\tpi\tTask\\ log\t-\t2\t0\t\t\tinvalid\t\n\
        0\t@4\t%8\t3\t0\t1\t/tmp\tnode\tOther\\ name\t\t2\t1\tactive:id\t\t-5\t\n\
        0\t@4\t%9\t3\t1\t0\t/tmp\tfish\tOther\\ name\t\t2\t1\t\t\t\t\n\
        0\t@5\t%10\t4\t0\t1\t/tmp\tsh\tManual\\ name\t\t1\t0\t\t\t\t\n";

    #[test]
    fn inventory_decodes_tmux_quoting_and_omits_dead_panes() {
        let snapshot: &[u8] = b"100\t101\\|\\%4:permission\\|\\%4=event\\|\\%5:busy\\|\\%6:needs_input\\|\\%7:busy\\|\\%8:done\\|\\%9:idle\\|\\%100:done\\|\\%010:done\\|+\\%4_+\\%6_+\\%100_+\\%010_\t\\|\\%6_review\\ code\\|\\%9_read_me\\|\\%100_other\\|\\%010_other\\|\t\n";
        let panes = parse_inventory(&[snapshot, ROWS].concat()).unwrap();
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
                (6, "Pi", true, 0),
                (7, "Pi", true, 0),
                (8, "Pi", true, -5),
                (9, "Pi", true, 0),
                (10, "Manual name", false, 0),
            ]
        );
        assert_eq!(
            panes[0].cwd.as_os_str().as_encoded_bytes(),
            b"/home/user/workspace/a\tb\n\\c/\xff"
        );
        assert_eq!(panes[0].window_name, "Auto name");
        assert_eq!(panes[0].window_flags, "*Z");
        assert_eq!(panes[0].window_panes, 2);
        assert_eq!(
            panes
                .iter()
                .map(|pane| (pane.state, pane.unread, pane.topic.as_str()))
                .collect::<Vec<_>>(),
            [
                (Some("permission"), true, ""),
                (Some("needs input"), true, "review code"),
                (Some("busy"), false, ""),
                (Some("done"), false, ""),
                (Some("idle"), false, "read_me"),
                (None, false, ""),
            ]
        );
    }

    #[test]
    fn missing_or_expired_snapshot_leaves_inventory_usable() {
        for snapshot in [
            b"100\t\t\t\n".as_slice(),
            b"100\t100\\|\\%9:busy\\|+\\%9_\t\\|\\%9_stale\\|\t\n",
        ] {
            let panes = parse_inventory(&[snapshot, ROWS].concat()).unwrap();
            for (pane, label) in [(&panes[1], "zsh"), (&panes[4], "fish")] {
                assert_eq!(pane.label, label);
                assert!(!pane.agent);
                assert!(pane.state.is_none());
                assert!(!pane.unread);
                assert!(pane.topic.is_empty());
            }
        }
    }
}
