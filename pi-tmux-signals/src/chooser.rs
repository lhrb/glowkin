use crate::{Signal, Source};
use std::collections::HashMap;
use std::fmt::Write as _;
use std::fs::Metadata;
use std::io;
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const OPTION: &str = "@glowkin-pi-signals";
const TOPICS_OPTION: &str = "@glowkin-pi-topics";
const RENEW: Duration = Duration::from_secs(2);
const LEASE_SECONDS: u64 = 6;

struct PaneState {
    instance: String,
    label: &'static str,
    attention_event: Option<u128>,
    topic: Option<String>,
}

pub(crate) struct Chooser {
    socket: PathBuf,
    generation: String,
    next_server_check: Option<Instant>,
    states: HashMap<String, PaneState>,
    topics_dirty: bool,
    pending: HashMap<String, bool>,
    last_event: u128,
    next_refresh: Instant,
    failed: bool,
}

impl Chooser {
    pub(crate) fn start(socket: &Path, expected: Option<&str>) -> io::Result<Self> {
        if !socket.is_absolute() {
            return Err(io::Error::other("expected an absolute tmux socket path"));
        }
        let generation = server_generation(socket)?;
        if expected.is_some_and(|expected| expected != generation) {
            return Err(io::Error::other("the tmux server has changed"));
        }
        Ok(Self {
            socket: socket.into(),
            generation,
            next_server_check: expected.map(|_| Instant::now()),
            states: HashMap::new(),
            topics_dirty: true, // Clear any snapshot left by the preceding receiver.
            pending: HashMap::new(),
            last_event: 0,
            next_refresh: Instant::now(),
            failed: false,
        })
    }

    pub(crate) fn observe(&mut self, signal: Signal) {
        let Signal {
            source,
            state,
            topic,
        } = signal;
        let Source { pane, instance } = source;
        let attention = matches!(state, "done" | "needs_input" | "needs_permission");
        if state == "gone" {
            let Some(old) = self.states.remove(&pane) else {
                return;
            };
            self.topics_dirty |= old.topic.is_some();
        } else {
            let label = if state == "needs_permission" {
                "permission"
            } else {
                state
            };
            let old = self.states.get_mut(&pane);
            let topic_changed =
                old.as_ref().and_then(|old| old.topic.as_deref()) != topic.as_deref();
            self.topics_dirty |= topic_changed;
            if let Some(old) = old.filter(|old| old.instance == instance && old.label == label) {
                if topic_changed {
                    old.topic = topic;
                    // A title change is not a state transition or a new unread event.
                    self.refresh();
                }
                return;
            }
            let attention_event = attention.then(|| {
                let now = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .unwrap_or_default();
                self.last_event = now.as_nanos().max(self.last_event + 1);
                self.last_event
            });
            self.states.insert(
                pane.clone(),
                PaneState {
                    instance,
                    label,
                    attention_event,
                    topic,
                },
            );
        }
        self.pending.insert(pane, attention);
        self.refresh();
    }

    pub(crate) fn is_current(&self) -> bool {
        server_generation(&self.socket).is_ok_and(|value| value == self.generation)
    }

    pub(crate) fn advertise(&self, path: &Path, endpoint: &Metadata) -> io::Result<()> {
        // Encode the pathname as data, not as part of tmux's command syntax.
        let mut encoded = String::new();
        for byte in path.as_os_str().as_encoded_bytes() {
            write!(encoded, "{byte:02x}").expect("writing to a String cannot fail");
        }
        // Identify the actual entry too, so a different listener at the same
        // path cannot inherit a stopped receiver's registration.
        let changed =
            i128::from(endpoint.ctime()) * 1_000_000_000 + i128::from(endpoint.ctime_nsec());
        let value = format!("{encoded}:{}:{}:{changed}", endpoint.dev(), endpoint.ino());
        self.update(&format!(
            "set-option -s @glowkin-pi-topic-endpoint {value} ; set-option -s @glowkin-pi-socket {value}"
        ))
    }

    pub(crate) fn wait(&mut self) -> io::Result<Option<Duration>> {
        if self
            .next_server_check
            .is_some_and(|at| Instant::now() >= at)
        {
            if !self.is_current() {
                return Err(io::ErrorKind::NotConnected.into());
            }
            self.next_server_check = Some(Instant::now() + RENEW);
        }
        let refresh = !self.states.is_empty() || self.failed;
        if refresh && Instant::now() >= self.next_refresh {
            self.refresh();
        }
        Ok(self
            .next_server_check
            .into_iter()
            .chain(refresh.then_some(self.next_refresh))
            .min()
            .map(|at| at.saturating_duration_since(Instant::now())))
    }

    pub(crate) fn refresh(&mut self) {
        match self.publish() {
            Ok(()) => {
                self.pending.clear();
                self.topics_dirty = false;
                self.failed = false;
            }
            Err(err) if !self.failed => {
                eprintln!("could not update Pi chooser status: {err}");
                self.failed = true;
            }
            Err(_) => {}
        }
        self.next_refresh = Instant::now() + RENEW;
    }

    fn publish(&self) -> io::Result<()> {
        // Write topics first so retrying a failed topic write can't recreate an acknowledged dot.
        let mut command = String::new();
        if self.topics_dirty {
            let mut topics = String::new();
            for (pane, state) in &self.states {
                if let Some(topic) = &state.topic {
                    write!(topics, "|{pane}_{topic}").expect("writing to a String cannot fail");
                }
            }
            if topics.is_empty() {
                write!(command, "set-option -suq {TOPICS_OPTION} ; ")
                    .expect("writing to a String cannot fail");
            } else {
                // The validated topic alphabet excludes tmux syntax and the record delimiter.
                write!(command, "set-option -s {TOPICS_OPTION} '{topics}|' ; ")
                    .expect("writing to a String cannot fail");
            }
        }
        if self.states.is_empty() {
            write!(command, "set-option -suq {OPTION}").expect("writing to a String cannot fail");
        } else {
            // The lease hides labels if the receiver stops without seeing disconnects.
            let epoch = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default();
            let mut snapshot = format!("{}|", epoch.as_secs() + LEASE_SECONDS);
            for (pane, state) in &self.states {
                // Pane IDs and state names come from the receiver's validated frames.
                write!(snapshot, "{pane}:{}|", state.label)
                    .expect("writing to a String cannot fail");
                if let Some(event) = state.attention_event {
                    // Keep the chooser's unread tail unchanged. This record identifies
                    // the source and transition even across lease renewals.
                    write!(
                        snapshot,
                        "{pane}={}{:08x}{event:024x}|",
                        state.instance,
                        std::process::id(),
                    )
                    .expect("writing to a String cannot fail");
                }
            }
            // tmux owns acknowledgements. Preserve its live marker tail on renewal,
            // but replace each changed pane's marker in the same format expansion.
            snapshot.push_str("#{?#{E:@glowkin-pi-lease-live},#{s/^[^+]*//");
            if !self.pending.is_empty() {
                let changed = self
                    .pending
                    .keys()
                    .map(String::as_str)
                    .collect::<Vec<_>>()
                    .join("|");
                write!(snapshot, ";s/[+]({changed})_//").expect("writing to a String cannot fail");
            }
            write!(snapshot, ":{OPTION}}},}}").expect("writing to a String cannot fail");
            for (pane, attention) in &self.pending {
                if *attention {
                    write!(
                        snapshot,
                        "#{{?#{{m:*+{pane}_*,#{{E:@glowkin-pi-viewed-panes}}}},,+{pane}_}}"
                    )
                    .expect("writing to a String cannot fail");
                }
            }
            write!(command, "set-option -sF {OPTION} '{snapshot}'")
                .expect("writing to a String cannot fail");
        }
        self.update(&command)
    }

    fn update(&self, command: &str) -> io::Result<()> {
        // The same socket path could later belong to a server with different panes.
        let same_server = format!("#{{==:#{{pid}}:#{{start_time}},{}}}", self.generation);
        let output = tmux(&self.socket)
            .args(["if-shell", "-F", &same_server, command])
            .output()?;
        if !output.status.success() {
            return Err(io::Error::other(
                String::from_utf8_lossy(&output.stderr).trim(),
            ));
        }
        Ok(())
    }
}

fn server_generation(socket: &Path) -> io::Result<String> {
    let output = tmux(socket)
        .args(["display-message", "-p", "#{pid}:#{start_time}"])
        .output()?;
    let generation = String::from_utf8_lossy(&output.stdout);
    let generation = generation.trim();
    if output.status.success()
        && generation
            .split_once(':')
            .is_some_and(|(pid, start)| pid.parse::<u32>().is_ok() && start.parse::<u64>().is_ok())
    {
        Ok(generation.into())
    } else {
        Err(io::Error::other("could not identify the tmux server"))
    }
}

fn tmux(socket: &Path) -> Command {
    let mut command = Command::new("tmux");
    command.args(["-N", "-S"]).arg(socket);
    command
}
