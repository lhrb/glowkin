mod chooser;
mod startup;

use chooser::Chooser;
use std::collections::HashMap;
use std::env;
use std::fs;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::Path;
use std::sync::mpsc::{self, RecvTimeoutError, SyncSender};
use std::thread;

#[derive(Clone, Debug, Eq, PartialEq)]
struct Source {
    pane: String,
    instance: String,
}

#[derive(Debug, Eq, PartialEq)]
struct Signal {
    source: Source,
    state: &'static str,
    topic: Option<String>,
}

const MAX_TOPIC_BYTES: usize = 64;
// Pane, instance, longest state, topic, and three tabs plus newline.
const MAX_FRAME_BYTES: u64 = 11 + 32 + 16 + MAX_TOPIC_BYTES as u64 + 4;

fn read_signal(reader: &mut impl BufRead) -> Option<Signal> {
    // Cap the frame before allocating or validating. Invalid streams are closed.
    let mut frame = Vec::new();
    reader
        .take(MAX_FRAME_BYTES)
        .read_until(b'\n', &mut frame)
        .ok()?;
    let mut fields = str::from_utf8(&frame).ok()?.strip_suffix('\n')?.split('\t');
    let pane = fields.next()?;
    let instance = fields.next()?;
    let state = match fields.next()? {
        "idle" => "idle",
        "busy" => "busy",
        "needs_permission" => "needs_permission",
        "needs_input" => "needs_input",
        "done" => "done",
        _ => return None,
    };
    let topic = fields.next();
    let digits = pane.strip_prefix('%')?;
    if fields.next().is_some()
        || topic.is_some_and(|topic| {
            topic.is_empty()
                || topic.len() > MAX_TOPIC_BYTES
                || !topic.chars().all(|c| {
                    c.is_alphabetic() || c.is_numeric() || matches!(c, ' ' | '.' | '_' | '/' | '-')
                })
        })
        || digits.is_empty()
        || digits.len() > 10
        || !digits.bytes().all(|b| b.is_ascii_digit())
        || instance.len() != 32
        || !instance
            .bytes()
            .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
    {
        return None;
    }
    Some(Signal {
        source: Source {
            pane: pane.into(),
            instance: instance.into(),
        },
        state,
        topic: topic.map(String::from),
    })
}

enum Event {
    Signal {
        connection: u64,
        first: bool,
        signal: Signal,
    },
    Closed {
        connection: u64,
        source: Source,
    },
    ListenerFailed(io::Error),
}

fn read_stream(connection: u64, stream: UnixStream, events: SyncSender<Event>) {
    let mut reader = BufReader::new(stream);
    let mut claimed = None;
    while let Some(signal) = read_signal(&mut reader) {
        let first = claimed.is_none();
        if first {
            claimed = Some(signal.source.clone());
        } else if claimed.as_ref() != Some(&signal.source) {
            break;
        }
        if events
            .send(Event::Signal {
                connection,
                first,
                signal,
            })
            .is_err()
        {
            return;
        }
    }
    drop(reader);
    if let Some(source) = claimed {
        let _ = events.send(Event::Closed { connection, source });
    }
}

struct PaneConnection {
    id: u64,
    active: bool,
}

#[derive(Default)]
struct Panes(HashMap<String, PaneConnection>);

impl Panes {
    fn observe(&mut self, event: Event) -> io::Result<Option<Signal>> {
        let output = match event {
            Event::Signal {
                connection,
                first,
                signal,
            } => {
                let owner = self.0.get(&signal.source.pane);
                if first && owner.is_none_or(|old| old.id < connection) {
                    self.0.insert(
                        signal.source.pane.clone(),
                        PaneConnection {
                            id: connection,
                            active: true,
                        },
                    );
                    Some(signal)
                } else if !first && owner.is_some_and(|old| old.active && old.id == connection) {
                    Some(signal)
                } else {
                    None
                }
            }
            Event::Closed { connection, source } => {
                let owner = self.0.get_mut(&source.pane);
                if let Some(owner) = owner.filter(|old| old.active && old.id == connection) {
                    // Keep the watermark so a delayed first frame can't resurrect an old stream.
                    owner.active = false;
                    Some(Signal {
                        source,
                        state: "gone",
                        topic: None,
                    })
                } else {
                    None
                }
            }
            Event::ListenerFailed(err) => return Err(err),
        };
        Ok(output)
    }
}

fn bind(path: &Path) -> io::Result<UnixListener> {
    if !path.is_absolute() || path.file_name().is_none() {
        return Err(io::Error::other("expected an absolute socket path"));
    }
    let parent = fs::symlink_metadata(path.parent().expect("absolute socket has a parent"))?;
    // On Linux /proc/self is owned by the process's effective user for this binary.
    let uid = fs::metadata("/proc/self")?.uid();
    if !parent.is_dir() || parent.uid() != uid || parent.permissions().mode() & 0o777 != 0o700 {
        return Err(io::Error::other(
            "socket parent must be a directory owned by you with mode 0700",
        ));
    }
    // Never remove or replace an existing entry, even if it looks like a socket.
    UnixListener::bind(path)
}

fn receive(
    listener: UnixListener,
    mut chooser: Option<Chooser>,
    print_events: bool,
) -> io::Result<()> {
    if let Some(chooser) = &mut chooser {
        chooser.refresh();
    }
    let (events, incoming) = mpsc::sync_channel(64);
    thread::spawn(move || {
        for (connection, stream) in (0..).zip(listener.incoming()) {
            match stream {
                Ok(stream) => {
                    let events = events.clone();
                    thread::spawn(move || read_stream(connection, stream, events));
                }
                Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
                Err(err) => {
                    let _ = events.send(Event::ListenerFailed(err));
                    break;
                }
            }
        }
    });

    let mut panes = Panes::default();
    let mut stdout = print_events.then(|| io::stdout().lock());
    while !startup::stopping() {
        let timeout = match &mut chooser {
            Some(chooser) => chooser.wait()?,
            None => None,
        };
        let event = match timeout {
            Some(timeout) => match incoming.recv_timeout(timeout) {
                Ok(event) => event,
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => break,
            },
            None => match incoming.recv() {
                Ok(event) => event,
                Err(_) => break,
            },
        };
        if let Some(signal) = panes.observe(event)? {
            if let Some(stdout) = &mut stdout {
                writeln!(
                    stdout,
                    "{}\t{}\t{}",
                    signal.source.pane, signal.source.instance, signal.state
                )?;
                stdout.flush()?;
            }
            if let Some(chooser) = &mut chooser {
                chooser.observe(signal);
            }
        }
    }
    Ok(())
}

fn main() -> io::Result<()> {
    let mut args = env::args_os().skip(1);
    let usage = || {
        io::Error::other(
            "usage: pi-tmux-signals SIGNAL_SOCKET [--tmux-socket TMUX_SOCKET]\n       pi-tmux-signals --serve SIGNAL_SOCKET TMUX_SOCKET PID:START_TIME",
        )
    };
    let path = args.next().ok_or_else(usage)?;
    if path == "--serve" {
        let path = args.next().ok_or_else(usage)?;
        let socket = args.next().ok_or_else(usage)?;
        let generation = args
            .next()
            .and_then(|arg| arg.into_string().ok())
            .filter(|_| args.next().is_none())
            .ok_or_else(usage)?;
        let chooser = Chooser::start(Path::new(&socket), Some(&generation))?;
        return startup::serve(Path::new(&path), chooser);
    }
    let chooser = match args.next() {
        None => None,
        Some(flag) if flag == "--tmux-socket" => {
            let socket = args
                .next()
                .filter(|_| args.next().is_none())
                .ok_or_else(usage)?;
            Some(Chooser::start(Path::new(&socket), None)?)
        }
        _ => return Err(usage()),
    };
    match receive(bind(Path::new(&path))?, chooser, true) {
        Err(err) if err.kind() == io::ErrorKind::BrokenPipe => Ok(()),
        result => result,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const OLD: &str = "0123456789abcdef0123456789abcdef";
    const NEW: &str = "0123456789abcdef0123456789abcdea";

    #[test]
    fn accepts_only_complete_state_frames() {
        for state in ["idle", "busy", "done", "needs_input", "needs_permission"] {
            let valid = format!("%1234567890\t{OLD}\t{state}\n");
            assert_eq!(
                read_signal(&mut valid.as_bytes()).map(|signal| (signal.state, signal.topic)),
                Some((state, None))
            );
        }
        for invalid in [
            format!("%0\t{OLD}\tidle"),
            format!("%0\t{OLD}\tgone\n"),
            format!("%0\t{OLD}\tidle\textra\tfield\n"),
            format!("%0\t{OLD}\tneeds input\n"),
            format!("%0\t{OLD}\t{}\n", "x".repeat(64)),
            format!("\x1b[0m\t{OLD}\tidle\n"),
            "%0\tsession/path\tidle\n".into(),
        ] {
            assert!(read_signal(&mut invalid.as_bytes()).is_none());
        }
    }

    #[test]
    fn accepts_only_bounded_topics_with_allowed_characters() {
        let max_topic = "é".repeat(32);
        for topic in ["Fix Android_2 / reconnect.v1-Ⅳ", &max_topic] {
            let frame = format!("%1234567890\t{OLD}\tneeds_permission\t{topic}\n");
            assert_eq!(
                read_signal(&mut frame.as_bytes()).and_then(|signal| signal.topic),
                Some(topic.into())
            );
        }
        for topic in [
            "",
            &"é".repeat(33),
            "#{pane_id}",
            "a|b",
            "x';",
            "x\r",
            "x\x1b",
        ] {
            let frame = format!("%0\t{OLD}\tidle\t{topic}\n");
            assert!(read_signal(&mut frame.as_bytes()).is_none());
        }
    }

    #[test]
    fn late_updates_and_exit_cannot_affect_replacement_or_other_pane() {
        let mut panes = Panes::default();
        let original = Source {
            pane: "%0".into(),
            instance: OLD.into(),
        };
        let replacement = Source {
            pane: "%0".into(),
            instance: NEW.into(),
        };
        let other = Source {
            pane: "%1".into(),
            instance: OLD.into(),
        };
        let signal =
            |connection, first, source: &Source, state, topic: Option<&str>| Event::Signal {
                connection,
                first,
                signal: Signal {
                    source: source.clone(),
                    state,
                    topic: topic.map(String::from),
                },
            };
        let closed = |connection, source: &Source| Event::Closed {
            connection,
            source: source.clone(),
        };
        let mut observe = |event| {
            panes
                .observe(event)
                .unwrap()
                .map(|signal| (signal.source, signal.state, signal.topic))
        };
        assert_eq!(
            observe(signal(0, true, &original, "done", Some("Original"))),
            Some((original.clone(), "done", Some("Original".into())))
        );
        assert_eq!(
            observe(signal(1, true, &other, "idle", None)),
            Some((other.clone(), "idle", None))
        );
        assert_eq!(
            observe(signal(3, true, &replacement, "idle", None)),
            Some((replacement.clone(), "idle", None))
        );
        assert_eq!(
            observe(signal(
                0,
                false,
                &original,
                "needs_permission",
                Some("Late")
            )),
            None
        );
        assert_eq!(observe(closed(0, &original)), None);
        assert_eq!(
            observe(closed(3, &replacement)),
            Some((replacement.clone(), "gone", None))
        );
        assert_eq!(observe(signal(2, true, &original, "done", None)), None);
        assert_eq!(observe(signal(2, false, &original, "idle", None)), None);
        assert_eq!(observe(closed(2, &original)), None);
        assert_eq!(
            observe(signal(4, true, &replacement, "busy", None)),
            Some((replacement, "busy", None))
        );
        assert_eq!(
            observe(signal(1, false, &other, "busy", None)),
            Some((other.clone(), "busy", None))
        );
        assert_eq!(observe(closed(1, &other)), Some((other, "gone", None)));
    }
}
