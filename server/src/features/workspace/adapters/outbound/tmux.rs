use std::{
    collections::{HashMap, HashSet},
    ffi::{CString, OsStr},
    fmt::Write,
    io,
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    process::Stdio,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use futures_util::{StreamExt, stream};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    process::Command,
    sync::Semaphore,
    task::spawn_blocking,
    time::timeout,
};

use super::{
    CloseError, CloseMode, Folder, InputError, LiteralText, OpenError, Pane, PaneActivity,
    PaneInput, PaneInputCommand, PaneKey, PaneMode, PaneTarget, PiChatError, PiInstanceId,
    ReadError, Session, Target, UnreadToken, Workspace, read_pi_chat, saved_chat::SavedChatError,
};

const DEADLINE: Duration = Duration::from_secs(2);
const OUTPUT_LIMIT: usize = 64 * 1024;
const SIGNALS: &str = "@glowkin-pi-signals";
// Pi registers on the pane. Block any nonempty active marker without depending
// on the foreground process name or a responsive Pi socket. tmux format lookup
// may also see an inherited value; treat that reserved option conservatively.
const PI_ACTIVE: &str = "#{m:active:?*,#{@glowkin-chat}}";
// tmux executes after-capture-pane even with -p. Refuse hooks rather than
// running arbitrary PC actions or temporarily changing tmux configuration.
const PANE_READ_ELIGIBLE: &str = "#{==:#{after-capture-pane},}";
const PATH_FIELD: &str = "#{?#{==:#{pane_dead},0},#{q:pane_current_path},}\t";
const MODE_FIELDS: &str =
    "#{?#{==:#{pane_dead},0},#{q:pane_current_command},}\t#{q:@glowkin-chat}\t";
const MODE_BUDGET: Duration = Duration::from_millis(400);

pub(crate) struct Tmux {
    socket: Option<PathBuf>,
    slots: Arc<Semaphore>,
    mode_slots: Semaphore,
}

impl Tmux {
    pub(crate) fn new(socket: Option<PathBuf>) -> Self {
        Self {
            socket,
            slots: Arc::new(Semaphore::new(4)),
            mode_slots: Semaphore::new(4),
        }
    }

    pub(crate) async fn inventory(&self) -> Workspace {
        // Retry without topics before dropping older metadata. Signal failures
        // (including output overflow) must not cost folder data.
        for (with_signals, with_modes, with_topics) in [
            (true, true, true),
            (true, true, false),
            (true, false, true),
            (true, false, false),
            (false, true, false),
            (false, false, false),
        ] {
            if let Ok(out) = self
                .list_panes(true, with_signals, with_modes, with_topics)
                .await
                && out.status.success()
                && let Some((mut workspace, candidates)) =
                    parse_inventory(&out.stdout, true, with_signals, with_modes, with_topics)
            {
                if let Workspace::Ready(session) = &mut workspace {
                    self.verify_modes(session, candidates).await;
                }
                return workspace;
            }
        }
        // A metadata failure must not cost any required inventory fields.
        match self.list_panes(false, false, false, false).await {
            Ok(out) if out.status.success() => {
                parse_inventory(&out.stdout, false, false, false, false)
                    .map_or(Workspace::Unavailable, |(workspace, _)| workspace)
            }
            _ => Workspace::Unavailable,
        }
    }

    async fn verify_modes(&self, session: &mut Session, candidates: Vec<Option<String>>) {
        let session_target = session.target;
        let candidates: Vec<_> = session
            .panes
            .iter()
            .zip(candidates)
            .enumerate()
            .filter_map(|(index, (pane, candidate))| {
                let target = PaneTarget {
                    session: session_target,
                    window_id: pane.window_id.strip_prefix('@')?.parse().ok()?,
                    pane_id: pane.pane_id.strip_prefix('%')?.parse().ok()?,
                };
                Some((index, target, candidate?))
            })
            .collect();
        // A slow or unreachable Pi instance must not hold up the workspace inventory.
        let mut probes = stream::iter(candidates)
            .map(|(index, target, instance)| async move {
                let expected = PiInstanceId::new(&instance)?;
                let _slot = self.mode_slots.acquire().await.ok()?;
                read_pi_chat(self, target, Some(expected), false, false, false, false)
                    .await
                    .ok()?;
                Some((index, instance))
            })
            .buffer_unordered(4);
        let _ = timeout(MODE_BUDGET, async {
            while let Some(verified) = probes.next().await {
                if let Some((index, instance)) = verified {
                    session.panes[index].mode = Some(PaneMode::Pi(instance));
                }
            }
        })
        .await;
    }

    pub(super) async fn saved_chat_candidates(
        &self,
    ) -> Result<(Target, Vec<PaneTarget>), SavedChatError> {
        // Scan alive panes with a pane-local registration, even if an eligibility
        // guard will later prevent verifying one. Never trust inherited markers.
        let registered = "#{O/p:#{?#{==:#{option_name},@glowkin-chat},#{?#{m/r:^exited:[0-9a-f]{32}$,#{option_value}},,1},}}";
        // The format parser sees braces in a regex as syntax, so spell out the count.
        let registered = registered.replace("[0-9a-f]{32}", &"[0-9a-f]".repeat(32));
        let rows = format!(
            "#{{S:#{{pid}} #{{start_time}} #{{session_id}}\n#{{W:#{{P:#{{?#{{&&:#{{==:#{{pane_dead}},0}},{registered}}},#{{window_id}} #{{pane_id}}\n,}}}}}}}}"
        );
        let format = format!("#{{?#{{==:#{{server_sessions}},1}},#{{s/\n$//:{rows}}},conflict}}");
        let out = self
            .run(&["list-commands", "-F", &format, "new-window"])
            .await
            .map_err(|_| SavedChatError::Unavailable)?;
        if !out.status.success() || !out.stderr.is_empty() {
            let error = String::from_utf8_lossy(&out.stderr);
            return Err(
                if no_server(&error) && !error.trim_end().ends_with(" (Permission denied)") {
                    SavedChatError::Conflict
                } else {
                    SavedChatError::Unavailable
                },
            );
        }
        if out.stdout == b"conflict\n" {
            return Err(SavedChatError::Conflict);
        }
        fn parse(bytes: &[u8]) -> Option<(Target, Vec<PaneTarget>)> {
            let mut rows = std::str::from_utf8(bytes).ok()?.lines();
            let mut header = rows.next()?.split(' ');
            let target = Target {
                server_pid: header.next()?.parse().ok()?,
                server_start: header.next()?.parse().ok()?,
                session_id: header.next()?.strip_prefix('$')?.parse().ok()?,
            };
            if header.next().is_some() {
                return None;
            }
            let panes = rows
                .map(|row| {
                    let (window, pane) = row.split_once(' ')?;
                    Some(PaneTarget {
                        session: target,
                        window_id: window.strip_prefix('@')?.parse().ok()?,
                        pane_id: pane.strip_prefix('%')?.parse().ok()?,
                    })
                })
                .collect::<Option<_>>()?;
            Some((target, panes))
        }
        parse(&out.stdout).ok_or(SavedChatError::Unavailable)
    }

    async fn list_panes(
        &self,
        with_path: bool,
        with_signals: bool,
        with_modes: bool,
        with_topics: bool,
    ) -> io::Result<std::process::Output> {
        let path_field = if with_path { PATH_FIELD } else { "" };
        let mode_fields = if with_modes { MODE_FIELDS } else { "" };
        // list-commands expands inventory without after-list-panes or after-display-message hooks.
        // Emit a row per pane. The scoped option loop excludes inherited window options,
        // and q frames literal names.
        let name_field = "#{O/p:#{?#{==:#{option_name},@glowkin-name},#{q:option_value},}}";
        let fields = format!(
            "{name_field}\t{path_field}{mode_fields}#{{window_id}}\t#{{pane_id}}\t{PANE_READ_ELIGIBLE}\n"
        );
        let rows = format!(
            "#{{S:#{{pid}}\t#{{start_time}}\t#{{session_id}}\t#{{session_name}}\n#{{W:#{{P:{fields}}}}}}}"
        );
        let ready = if with_signals {
            format!("{rows}signals")
        } else {
            // Let list-commands supply the final newline without spending an extra byte.
            format!("#{{s/\n$//:{rows}}}")
        };
        let format =
            format!("#{{?#{{==:#{{server_sessions}},1}},{ready},count #{{server_sessions}}}}");
        let mut args = vec!["list-commands", "-F", &format, "list-windows"];
        if with_signals {
            // Read only server options in the same queue as inventory. Without -v,
            // show-options escapes topic line breaks. Keep raw signals last.
            let read = if with_topics {
                "show-options -sq @glowkin-pi-topics ; \
                 list-commands -F end-topics show-options ; show-options -sqv @glowkin-pi-signals"
            } else {
                "show-options -sqv @glowkin-pi-signals"
            };
            args.extend([
                ";",
                "if-shell",
                "-F",
                "#{&&:#{==:#{server_sessions},1},#{==:#{after-show-options},}}",
                read,
            ]);
        }
        self.run(&args).await
    }

    pub(crate) async fn open_shell(&self, target: Target) -> Result<(), OpenError> {
        let home = std::env::home_dir()
            .filter(|path| path.is_absolute())
            .ok_or(OpenError::Unavailable)?;
        let id = format!("${}", target.session_id);
        let exact = format!("{id}:");
        // if-shell -F inserts the branch into the same command queue without yielding.
        let guard = session_guard(&target);
        // tmux supplies SHELL from default-shell. Use multiple argv entries so tmux
        // executes the fixed launcher directly instead of interpreting it with that shell.
        let open = format!(
            "new-window -d -P -F opened -t '{exact}' /bin/sh -c 'HOME=\"$1\"; export HOME; cd -P -- \"$HOME\" || exit; exec \"$SHELL\" -i' glowkin {}",
            quote_tmux_argument(home.as_os_str()),
        );
        let out = self
            .run(&[
                "if-shell",
                "-F",
                "-t",
                &exact,
                &guard,
                &open,
                "display-message -p stale",
            ])
            .await
            .map_err(|error| match error.kind() {
                io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied => OpenError::Unavailable,
                _ => OpenError::Uncertain,
            })?;
        if out.status.success() {
            return match out.stdout.as_slice() {
                b"opened\n" => Ok(()),
                b"stale\n" => Err(OpenError::Unavailable),
                _ => Err(OpenError::Uncertain),
            };
        }
        let error = String::from_utf8_lossy(&out.stderr);
        if error.trim_end() == format!("can't find session: {id}") || no_server(&error) {
            Err(OpenError::Unavailable)
        } else {
            Err(OpenError::Uncertain)
        }
    }

    pub(crate) async fn close_pane(
        &self,
        target: PaneTarget,
        mode: CloseMode<'_>,
        closes_window: bool,
    ) -> Result<(), CloseError> {
        let (pane, guard) = pane_selection(&target);
        // Missing counts must not look like a split or a surviving window.
        let counts =
            "#{&&:#{m/r:^[1-9][0-9]*$,#{session_windows}},#{m/r:^[1-9][0-9]*$,#{window_panes}}}";
        let live_target = format!("#{{&&:{guard},#{{&&:#{{==:#{{pane_dead}},0}},{counts}}}}}");
        let last_pane = "#{==:#{window_panes},1}";
        // A session can have several links to the same window. Killing its last
        // pane removes all those links, so another link is not enough.
        let other_windows = format!(
            "#{{W:#{{?#{{&&:#{{m/r:^@[0-9]+$,#{{window_id}}}},#{{!=:#{{window_id}},@{}}}}},1,}}}}",
            target.window_id,
        );
        let final_pane = format!(
            "#{{&&:{last_pane},#{{||:#{{==:#{{session_windows}},1}},#{{==:{other_windows},}}}}}}"
        );
        let shape = format!("#{{==:{last_pane},{}}}", u8::from(closes_window));
        // Require scoped option loops so a missing expansion cannot hide hooks.
        let scoped_options = "#{==:#{O/gs:#{?#{==:#{option_name},base-index},1,}},1}";
        let hooks = no_close_hooks(
            "after-kill-pane|command-error|client-active|client-closed|client-detached|\
             client-resized|client-session-changed|marked-pane-changed|pane-exited|pane-focus-in|\
             pane-focus-out|pane-mode-changed|pane-mode-exited|pane-prompt-closed|pane-resized|\
             session-closed|session-window-changed|window-closed|window-layout-changed|\
             window-pane-changed|window-renamed|window-resized|window-unlinked|window-unzoomed|\
             window-zoomed",
        );
        // Match inventory: require an observed command, and accept a terminal
        // only with no effective marker or a well-formed exited marker. Pi needs
        // the exact pane-local active marker, never an inherited registration.
        let mode = match mode {
            CloseMode::Pi(instance) => format!(
                "#{{==:#{{O/p:#{{?#{{==:#{{option_name}},@glowkin-chat}},#{{option_value}},}}}},active:{}}}",
                instance.as_str(),
            ),
            CloseMode::Terminal => format!(
                "#{{||:#{{==:#{{@glowkin-chat}},}},#{{m/r:^exited:{}$,#{{@glowkin-chat}}}}}}",
                "[0-9a-f]".repeat(32),
            ),
        };
        let can_close = [
            shape.as_str(),
            scoped_options,
            &hooks,
            PANE_READ_ELIGIBLE,
            "#{!=:#{pane_current_command},}",
            &mode,
        ]
        .into_iter()
        .fold("1".to_owned(), |guard, check| {
            format!("#{{&&:{guard},{check}}}")
        });
        // Each format branch runs in the same tmux queue, without yielding.
        // Verify the live target before refusing a final close, then check the
        // expected shape and all mutation guards before killing exactly one pane.
        let stale = "list-commands -F stale kill-pane";
        let script = format!(
            "if-shell -F -t '{pane}' '{live_target}' {{\n\
                if-shell -F -t '{pane}' '{final_pane}' {{ list-commands -F final kill-pane }} {{\n\
                    if-shell -F -t '{pane}' '{can_close}' {{\n\
                        kill-pane -t '{pane}'; list-commands -F closed kill-pane\n\
                    }} {{ {stale} }}\n\
                }}\n\
            }} {{ {stale} }}\n"
        );
        let out = self
            .run_tmux(&["source-file", "-"], Some(script.as_bytes()))
            .await
            .map_err(|_| CloseError::Uncertain)?;
        match (
            out.status.success(),
            out.stdout.as_slice(),
            out.stderr.as_slice(),
        ) {
            (true, b"closed\n", b"") => Ok(()),
            (true, b"final\n", b"") => Err(CloseError::WouldEndSession),
            (true, b"stale\n", b"") => Err(CloseError::Conflict),
            (false, b"", error)
                if no_server(&String::from_utf8_lossy(error))
                    && !error.trim_ascii_end().ends_with(b" (Permission denied)") =>
            {
                Err(CloseError::Conflict)
            }
            _ => Err(CloseError::Uncertain),
        }
    }

    pub(crate) async fn start_agent(&self, target: PaneTarget) -> Result<(), OpenError> {
        let launcher = self.find_pi_launcher().await?;
        let (pane, guard) = pane_selection(&target);
        let guard = format!("#{{&&:{guard},#{{==:#{{pane_dead}},0}}}}");
        // Read the same PC-local cwd used for folder grouping, without firing a hook.
        let format = format!(
            "anchor\t{}",
            pane_loop(&format!("#{{?{guard},#{{q:pane_current_path}}\t,}}"))
        );
        let out = self
            .run(&["list-commands", "-F", &format, "new-window"])
            .await
            .map_err(|_| OpenError::Uncertain)?;
        if !out.status.success() && no_server(&String::from_utf8_lossy(&out.stderr)) {
            return Err(OpenError::Unavailable);
        }
        if !out.status.success() || !out.stderr.is_empty() {
            return Err(OpenError::Uncertain);
        }
        let bytes = out
            .stdout
            .strip_prefix(b"anchor\t")
            .ok_or(OpenError::Uncertain)?;
        if bytes == b"\n" {
            return Err(OpenError::Unavailable);
        }
        let (path, tail) = read_quoted_field(bytes).ok_or(OpenError::Uncertain)?;
        if tail != b"\n" {
            return Err(OpenError::Uncertain);
        }
        folder_name(&path).ok_or(OpenError::Unavailable)?;

        // The pane may have changed since the read. Check identity and cwd again in
        // the same queue as new-window. Escape format syntax separately from tmux argv.
        let mut check = format!("#{{&&:{guard},#{{==:#{{pane_current_path}},").into_bytes();
        for &byte in &path {
            if matches!(byte, b'#' | b',' | b'}') {
                check.push(b'#');
            }
            check.push(byte);
        }
        check.extend_from_slice(b"}}");
        self.launch_pi(
            target.session,
            &pane,
            OsStr::from_bytes(&check),
            Path::new(OsStr::from_bytes(&path)),
            &launcher,
            None,
        )
        .await
        .map(|_| ())
    }

    pub(crate) async fn open_project(&self, target: Target, path: &Path) -> Result<(), OpenError> {
        let launcher = self.find_pi_launcher().await?;
        let session = format!("${}:", target.session_id);
        let guard = session_guard(&target);
        self.launch_pi(target, &session, OsStr::new(&guard), path, &launcher, None)
            .await
            .map(|_| ())
    }

    pub(super) async fn launch_saved_pi(
        &self,
        target: Target,
        cwd: &Path,
        file: &Path,
    ) -> Result<Option<PaneTarget>, SavedChatError> {
        let launcher = self
            .find_pi_launcher()
            .await
            .map_err(|_| SavedChatError::Unavailable)?;
        let session = format!("${}:", target.session_id);
        let guard = session_guard(&target);
        match self
            .launch_pi(
                target,
                &session,
                OsStr::new(&guard),
                cwd,
                &launcher,
                Some(file),
            )
            .await
        {
            Ok(pane) => Ok(pane),
            Err(OpenError::Uncertain) => Ok(None),
            Err(OpenError::Unavailable) => Err(SavedChatError::Conflict),
        }
    }

    async fn find_pi_launcher(&self) -> Result<PathBuf, OpenError> {
        let slot = Arc::clone(&self.slots)
            .try_acquire_owned()
            .map_err(|_| OpenError::Uncertain)?;
        let task = spawn_blocking(move || {
            let _slot = slot;
            pi_launcher()
        });
        timeout(DEADLINE, task)
            .await
            .map_err(|_| OpenError::Uncertain)?
            .map_err(|_| OpenError::Uncertain)?
            .ok_or(OpenError::Unavailable)
    }

    async fn launch_pi(
        &self,
        target: Target,
        selection: &str,
        guard: &OsStr,
        path: &Path,
        launcher: &Path,
        saved_file: Option<&Path>,
    ) -> Result<Option<PaneTarget>, OpenError> {
        let check = quote_tmux_argument(guard);
        let sid = target.session_id;
        let cwd = quote_tmux_argument(path.as_os_str());
        let launcher = quote_tmux_argument(launcher.as_os_str());
        let (format, file_check, saved_arg) = match saved_file {
            Some(file) => (
                "'opened #{window_id} #{pane_id}'",
                r#"[ -f "$4" ] && [ -r "$4" ] || exit 1; "#,
                format!(" --session {}", quote_tmux_argument(file.as_os_str())),
            ),
            None => ("opened", "", String::new()),
        };
        // -c expands tmux formats and tmux can fall back if its chdir fails. Instead
        // pass cwd as literal argv and exec only after an exact physical chdir.
        let script = format!(
            "if-shell -F -t '{selection}' {check} {{ \
                new-window -d -P -F {format} -t '${sid}:' -c / /bin/sh -c \
                'CDPATH= cd -P -- \"$1\" && [ \"$PWD\" = \"$1\" ] || exit 1; {file_check}shift; exec \"$@\"' glowkin {cwd} {launcher}{saved_arg} \
            }} {{ list-commands -F stale new-window }}\n"
        );
        let out = self
            .run_tmux(&["source-file", "-"], Some(script.as_bytes()))
            .await
            .map_err(|_| OpenError::Uncertain)?;
        match (
            out.status.success(),
            out.stdout.as_slice(),
            out.stderr.as_slice(),
        ) {
            (true, b"opened\n", b"") if saved_file.is_none() => Ok(None),
            (true, bytes, b"") if bytes.starts_with(b"opened ") && saved_file.is_some() => {
                let (window_id, pane_id) = std::str::from_utf8(bytes)
                    .ok()
                    .and_then(|line| {
                        line.strip_prefix("opened @")?
                            .strip_suffix('\n')?
                            .split_once(" %")
                    })
                    .and_then(|(window, pane)| Some((window.parse().ok()?, pane.parse().ok()?)))
                    .ok_or(OpenError::Uncertain)?;
                Ok(Some(PaneTarget {
                    session: target,
                    window_id,
                    pane_id,
                }))
            }
            (true, b"stale\n", b"") => Err(OpenError::Unavailable),
            (false, b"", error)
                if no_server(&String::from_utf8_lossy(error))
                    || error.trim_ascii_end()
                        == format!("can't find session: ${sid}").as_bytes() =>
            {
                Err(OpenError::Unavailable)
            }
            _ => Err(OpenError::Uncertain),
        }
    }

    pub(crate) async fn read_pane(
        &self,
        target: PaneTarget,
        terminal: bool,
    ) -> Result<String, ReadError> {
        let (pane, guard) = pane_read_selection(&target);
        // Both guards and the capture run without yielding. -p prints the
        // visible screen only (no history, attributes, or tmux paste buffer).
        let capture = format!("capture-pane -p -t '{pane}'");
        let branch = if terminal {
            // Prefix captures so pane contents cannot be mistaken for the lock response.
            format!(
                "if-shell -F -t '{pane}' '{PI_ACTIVE}' {{ list-commands -F locked capture-pane }} \
                 {{ list-commands -F captured capture-pane ; {capture} }}"
            )
        } else {
            capture
        };
        let out = self
            .run(&["if-shell", "-F", "-t", &pane, &guard, &branch])
            .await
            .map_err(|_| ReadError::CaptureFailed)?;
        if !out.status.success() || out.stdout.is_empty() {
            return Err(ReadError::TargetUnavailable);
        }
        let mut screen = out.stdout;
        if terminal {
            const PREFIX: &[u8] = b"captured\n";
            if screen == b"locked\n" {
                return Err(ReadError::PiActive);
            }
            if !screen.starts_with(PREFIX) || screen.len() == PREFIX.len() {
                return Err(ReadError::CaptureFailed);
            }
            screen.drain(..PREFIX.len());
        }
        String::from_utf8(screen).map_err(|_| ReadError::CaptureFailed)
    }

    pub(super) async fn pi_chat_marker(
        &self,
        target: &PaneTarget,
    ) -> Result<Option<String>, PiChatError> {
        let (pane, guard) = pane_read_selection(target);
        // Run the guard and the pane-local option read synchronously in one queue.
        // Without -A, show-options -p cannot return an inherited window option.
        // Do not fire after-show-options hooks. list-commands has no such hook.
        let script = format!(
            "if-shell -F -t '{pane}' '{guard}' {{\n\
                if-shell -F -t '{pane}' '#{{==:#{{after-show-options}},}}' {{\n\
                    list-commands -F eligible show-options\n\
                    show-options -pqv -t '{pane}' @glowkin-chat\n\
                }}\n\
            }} {{ list-commands -F stale show-options }}\n"
        );
        let output = self
            .run_tmux(&["source-file", "-"], Some(script.as_bytes()))
            .await
            .map_err(|_| PiChatError::Uncertain)?;
        parse_pi_chat_marker(output)
    }

    pub(super) async fn git_pane_path(
        &self,
        target: &PaneTarget,
        instance: PiInstanceId<'_>,
    ) -> Result<PathBuf, PiChatError> {
        let (pane, guard) = pane_selection(target);
        let guard = format!("#{{&&:{guard},#{{==:#{{pane_dead}},0}}}}");
        // Inspect the exact live pane and read its pane-local marker in one queue.
        // list-commands prints the cwd without invoking a display-message hook.
        let format = format!(
            "anchor\t{}",
            pane_loop(&format!("#{{?{guard},#{{q:pane_current_path}}\t,}}"))
        );
        let script = format!(
            "list-commands -F '{format}' show-options\n\
             if-shell -F -t '{pane}' '{guard}' {{\n\
                 if-shell -F -t '{pane}' '#{{==:#{{after-show-options}},}}' {{\n\
                     list-commands -F eligible show-options\n\
                     show-options -pqv -t '{pane}' @glowkin-chat\n\
                 }}\n\
             }}\n"
        );
        let output = self
            .run_tmux(&["source-file", "-"], Some(script.as_bytes()))
            .await
            .map_err(|_| PiChatError::Uncertain)?;
        let error = String::from_utf8_lossy(&output.stderr);
        if !output.status.success()
            && no_server(&error)
            && !error.trim_end().ends_with(" (Permission denied)")
        {
            return Err(PiChatError::Conflict);
        }
        if !output.status.success() || !output.stderr.is_empty() {
            return Err(PiChatError::Uncertain);
        }
        let bytes = output
            .stdout
            .strip_prefix(b"anchor\t")
            .ok_or(PiChatError::Uncertain)?;
        if bytes == b"\n" {
            return Err(PiChatError::Conflict);
        }
        let (path, tail) = read_quoted_field(bytes).ok_or(PiChatError::Uncertain)?;
        let active = format!("\neligible\nactive:{}\n", instance.as_str());
        if tail == b"\n" {
            return Err(PiChatError::Uncertain);
        }
        if tail != active.as_bytes() {
            return Err(PiChatError::Conflict);
        }
        folder_name(&path).ok_or(PiChatError::Unsupported)?;
        Ok(PathBuf::from(OsStr::from_bytes(&path)))
    }

    pub(super) async fn unread_token(&self, target: &PaneTarget) -> Option<String> {
        let out = self
            .run(&[
                "if-shell",
                "-F",
                "#{==:#{after-show-options},}",
                "show-options -sqv @glowkin-pi-signals",
            ])
            .await
            .ok()?;
        if !out.status.success() || !out.stderr.is_empty() {
            return None;
        }
        let pane = format!("%{}", target.pane_id);
        let (records, unread) = leased_signals(&out.stdout)?;
        if !unread_panes(unread).any(|id| id == pane.as_str()) {
            return None;
        }
        let mut tokens = records.split('|').filter_map(|record| {
            let (id, token) = record.split_once('=')?;
            (id == pane.as_str()).then_some(token)
        });
        let token = UnreadToken::new(tokens.next()?)?;
        tokens.next().is_none().then(|| token.as_str().to_owned())
    }

    pub(crate) async fn acknowledge_unread(
        &self,
        target: PaneTarget,
        instance: PiInstanceId<'_>,
        token: UnreadToken<'_>,
    ) -> io::Result<()> {
        let (pane, mut guard) = pane_read_selection(&target);
        let token = token.as_str();
        let instance = instance.as_str();
        for check in [
            "#{==:#{pane_dead},0}".to_owned(),
            "#{==:#{after-set-option},}".to_owned(),
            format!("#{{==:#{{@glowkin-chat}},active:{instance}}}"),
            format!("#{{e|>:#{{s/[|].*//:{SIGNALS}}},#{{T:#{{l:%s}}}}}}"),
            format!("#{{m:*|{pane}={token}|*,#{{{SIGNALS}}}}}"),
            format!("#{{m:*+{pane}_*,#{{{SIGNALS}}}}}"),
        ] {
            guard = format!("#{{&&:{guard},{check}}}");
        }
        // Compare and remove just this pane's marker in the same tmux queue.
        // Target the same pane so the after-set-option check applies to the mutation.
        let clear = format!("set-option -sF -t {pane} {SIGNALS} '#{{s/[+]{pane}_//:{SIGNALS}}}'");
        let out = self
            .run(&["if-shell", "-F", "-t", &pane, &guard, &clear])
            .await?;
        if out.status.success() && out.stderr.is_empty() {
            Ok(())
        } else {
            Err(io::Error::other("could not acknowledge Pi unread marker"))
        }
    }

    pub(crate) async fn send_input(&self, command: PaneInputCommand) -> Result<(), InputError> {
        let PaneInputCommand { target, input } = command;
        let (pane, mut guard) = pane_selection(&target);
        // Require explicit disabled values. Missing flags expand to empty.
        // tmux exposes synchronize-panes as a number or an on/off flag.
        for check in [
            "#{==:#{pane_in_mode},0}",
            "#{==:#{pane_dead},0}",
            "#{==:#{pane_input_off},0}",
            "#{||:#{==:#{synchronize-panes},0},#{==:#{synchronize-panes},off}}",
            "#{==:#{after-send-keys},}",
            &format!("#{{==:{PI_ACTIVE},0}}"),
        ] {
            guard = format!("#{{&&:{guard},{check}}}");
        }
        // An explicit empty client avoids borrowing an attached PC client.
        // A read-only attached client would otherwise fail and fire command-error.
        let literal = |text: &LiteralText| {
            format!(
                "send-keys -c '' -l -t {pane} -- {}",
                quote_tmux_argument(OsStr::new(text.as_str()))
            )
        };
        let send = match input {
            PaneInput::Text(text) => literal(&text),
            PaneInput::Command(text) => {
                format!("{}; send-keys -c '' -t {pane} Enter", literal(&text))
            }
            PaneInput::Key(key) => format!("send-keys -c '' -t {pane} {}", input_key(key)),
        };
        // source-file reads stdin before running the guard. if-shell -F runs the
        // parsed command block in the same queue, without yielding or reparsing text.
        // list-commands has no configurable after hook, unlike display-message.
        let script = format!(
            "if-shell -F -t '{pane}' \"{guard}\" {{ {send}; list-commands -F sent send-keys }} {{ list-commands -F rejected send-keys }}\n"
        );
        let out = self
            .run_tmux(&["source-file", "-"], Some(script.as_bytes()))
            .await
            .map_err(|error| match error.kind() {
                io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied => InputError::Rejected,
                _ => InputError::Uncertain,
            })?;
        match (out.status.success(), out.stdout.as_slice()) {
            (true, b"sent\n") => Ok(()),
            (true, b"rejected\n") => Err(InputError::Rejected),
            (false, b"") if no_server(&String::from_utf8_lossy(&out.stderr)) => {
                Err(InputError::Rejected)
            }
            _ => Err(InputError::Uncertain),
        }
    }

    async fn run(&self, args: &[&str]) -> io::Result<std::process::Output> {
        self.run_tmux(args, None).await
    }

    async fn run_tmux(
        &self,
        args: &[&str],
        stdin: Option<&[u8]>,
    ) -> io::Result<std::process::Output> {
        let _slot = self.slots.try_acquire().map_err(io::Error::other)?;
        timeout(DEADLINE, async {
            let mut command = Command::new("tmux");
            // Never start a server; force UTF-8 with the C locale.
            command.args(["-N", "-u"]);
            if let Some(socket) = &self.socket {
                command.arg("-S").arg(socket);
            }
            let mut child = command
                .args(args)
                .env_remove("TMUX")
                .env_remove("TMUX_PANE")
                .env("LC_ALL", "C")
                .stdin(if stdin.is_some() {
                    Stdio::piped()
                } else {
                    Stdio::null()
                })
                .stdout(Stdio::piped())
                .stderr(Stdio::piped())
                .kill_on_drop(true)
                .spawn()?;
            let stdout = child.stdout.take().unwrap();
            let stderr = child.stderr.take().unwrap();
            let pipe = child.stdin.take();
            let (status, stdout, stderr, written) = tokio::try_join!(
                child.wait(),
                read_bounded(stdout, io::ErrorKind::FileTooLarge),
                read_bounded(stderr, io::ErrorKind::Other),
                async move {
                    let written = match (pipe, stdin) {
                        (Some(mut pipe), Some(input)) => pipe.write_all(input).await,
                        _ => Ok(()),
                    };
                    // Keep tmux's connection error if the client closes stdin early.
                    Ok(written)
                },
            )?;
            if status.success() {
                written?;
            }
            Ok(std::process::Output {
                status,
                stdout,
                stderr,
            })
        })
        .await?
    }
}

fn pi_launcher() -> Option<PathBuf> {
    // Resolve only in absolute entries on the bridge's PATH, never in the project.
    std::env::split_paths(&std::env::var_os("PATH")?)
        .filter(|dir| dir.is_absolute())
        .map(|dir| dir.join("pi"))
        .find(|path| {
            let Ok(name) = CString::new(path.as_os_str().as_bytes()) else {
                return false;
            };
            // SAFETY: name is a live NUL-terminated pathname for this call.
            path.is_file() && unsafe { libc::access(name.as_ptr(), libc::X_OK) } == 0
        })
}

fn no_close_hooks(names: &str) -> String {
    // Check scopes separately so an empty local option cannot hide a configured
    // hook in another scope. Include other windows because focus and size can change.
    let configured = format!(
        "#{{?#{{&&:#{{m/r:^({names})$,#{{option_name}}}},#{{!=:#{{option_value}},}}}},1,}}"
    );
    format!(
        "#{{==:#{{O/gs:{configured}}}#{{O/gw:{configured}}}#{{O/s:{configured}}}#{{W:#{{O/w:{configured}}}#{{P:#{{O/p:{configured}}}}}}},}}"
    )
}

fn pane_loop(format: &str) -> String {
    format!("#{{S:#{{W:#{{P:{format}}}}}}}")
}

fn pane_read_selection(target: &PaneTarget) -> (String, String) {
    let (pane, guard) = pane_selection(target);
    (pane, format!("#{{&&:{guard},{PANE_READ_ELIGIBLE}}}"))
}

fn session_guard(target: &Target) -> String {
    format!(
        "#{{&&:#{{==:#{{server_sessions}},1}},#{{&&:#{{==:#{{session_id}},${}}},#{{==:#{{pid}}-#{{start_time}},{}-{}}}}}}}",
        target.session_id, target.server_pid, target.server_start,
    )
}

fn pane_selection(target: &PaneTarget) -> (String, String) {
    let session = &target.session;
    let pane = format!("%{}", target.pane_id);
    // Resolve the pane directly. A compound session:window.%pane target can
    // report the named window even when the pane belongs to another window.
    // if-shell can fall back to its client context if -t does not resolve.
    let checks = [
        "#{==:#{server_sessions},1}".to_owned(),
        format!(
            "#{{==:#{{pid}}-#{{start_time}},{}-{}}}",
            session.server_pid, session.server_start
        ),
        format!("#{{==:#{{session_id}},${}}}", session.session_id),
        format!("#{{==:#{{window_id}},@{}}}", target.window_id),
        format!("#{{==:#{{pane_id}},{pane}}}"),
    ];
    let guard = checks
        .into_iter()
        .reduce(|left, right| format!("#{{&&:{left},{right}}}"))
        .unwrap();
    (pane, guard)
}

fn parse_pi_chat_marker(output: std::process::Output) -> Result<Option<String>, PiChatError> {
    if !output.status.success() {
        let error = String::from_utf8_lossy(&output.stderr);
        if no_server(&error) && !error.trim_end().ends_with(" (Permission denied)") {
            return Err(PiChatError::Conflict);
        }
        return Err(PiChatError::Uncertain);
    }
    if !output.stderr.is_empty() {
        return Err(PiChatError::Uncertain);
    }
    match output.stdout.as_slice() {
        b"stale\n" => Err(PiChatError::Conflict),
        b"eligible\n" => Ok(None),
        bytes => {
            let marker = bytes
                .strip_prefix(b"eligible\n")
                .and_then(|value| value.strip_suffix(b"\n"))
                .ok_or(PiChatError::Uncertain)?;
            std::str::from_utf8(marker)
                .map(|marker| Some(marker.to_owned()))
                .map_err(|_| PiChatError::Uncertain)
        }
    }
}

fn no_server(error: &str) -> bool {
    error.starts_with("no server running on ")
        || (error.starts_with("error connecting to ")
            && (error.trim_end().ends_with(" (No such file or directory)")
                || error.trim_end().ends_with(" (Connection refused)")
                || error.trim_end().ends_with(" (Permission denied)")))
}

fn input_key(key: PaneKey) -> &'static str {
    match key {
        PaneKey::Enter => "Enter",
        PaneKey::Escape => "Escape",
        PaneKey::Up => "Up",
        PaneKey::Down => "Down",
        PaneKey::Left => "Left",
        PaneKey::Right => "Right",
        PaneKey::Backspace => "BSpace",
        PaneKey::CtrlC => "C-c",
        PaneKey::CtrlO => "C-o",
    }
}

async fn read_bounded(
    reader: impl AsyncReadExt + Unpin,
    overflow: io::ErrorKind,
) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    reader
        .take((OUTPUT_LIMIT + 1) as u64)
        .read_to_end(&mut bytes)
        .await?;
    if bytes.len() > OUTPUT_LIMIT {
        return Err(io::Error::new(overflow, "tmux output exceeded limit"));
    }
    Ok(bytes)
}

fn parse_inventory(
    bytes: &[u8],
    with_path: bool,
    with_signals: bool,
    with_modes: bool,
    with_topics: bool,
) -> Option<(Workspace, Vec<Option<String>>)> {
    if let Some(count) = bytes.strip_prefix(b"count ") {
        let workspace = match std::str::from_utf8(count)
            .ok()?
            .trim_end()
            .parse::<u32>()
            .ok()?
        {
            0 => Workspace::NoSession,
            2.. => Workspace::MultipleSessions,
            _ => return None,
        };
        return Some((workspace, Vec::new()));
    }
    let mut lines = bytes.splitn(2, |&byte| byte == b'\n');
    let header = lines.next()?;
    let mut bytes = lines.next()?;
    // tmux rejects control characters in session names.
    let header = String::from_utf8_lossy(header);
    let mut fields = header.splitn(4, '\t');
    let mut session = Session {
        target: Target {
            server_pid: fields.next()?.parse().ok()?,
            server_start: fields.next()?.parse().ok()?,
            session_id: fields.next()?.strip_prefix('$')?.parse().ok()?,
        },
        name: fields.next()?.to_owned(),
        panes: Vec::new(),
    };
    let mut signals = None;
    let mut candidates = Vec::new();
    let mut keys = HashMap::new();
    while !bytes.is_empty() {
        if with_signals && let Some(rest) = bytes.strip_prefix(b"signals\n") {
            signals = Some(rest);
            break;
        }
        let (name, mut row) = read_quoted_field(bytes)?;
        let path = if with_path {
            let (path, rest) = read_quoted_field(row)?;
            row = rest;
            Some(path)
        } else {
            None
        };
        let hint = if with_modes {
            let (command, rest) = read_quoted_field(row)?;
            let (marker, rest) = read_quoted_field(rest)?;
            row = rest;
            mode_hint(&command, &marker)
        } else {
            None
        };
        let mut lines = row.splitn(2, |&byte| byte == b'\n');
        let ids = lines.next()?;
        bytes = lines.next()?;
        let mut fields = std::str::from_utf8(ids).ok()?.splitn(3, '\t');
        let window_id = fields.next()?;
        window_id.strip_prefix('@')?.parse::<u32>().ok()?;
        let pane_id = fields.next()?;
        pane_id.strip_prefix('%')?.parse::<u32>().ok()?;
        let eligible = match fields.next()? {
            "0" => false,
            "1" => true,
            _ => return None,
        };
        let (mode, candidate) = match hint.filter(|_| eligible) {
            Some(ModeHint::Terminal) => (Some(PaneMode::Terminal), None),
            Some(ModeHint::Pi(instance)) => (None, Some(instance)),
            None => (None, None),
        };
        let working_directory = path
            .as_deref()
            .filter(|path| {
                matches!(mode, Some(PaneMode::Terminal)) && is_observed_absolute_path(path)
            })
            .and_then(display_safe_path_text)
            .map(str::to_owned);
        let folder = path.and_then(|path| {
            let name = folder_name(&path)?.to_owned();
            let next_key = keys.len();
            let key = *keys.entry(path).or_insert(next_key);
            Some(Folder {
                key: key.to_string(),
                name,
            })
        });
        session.panes.push(Pane {
            window_id: window_id.to_owned(),
            pane_id: pane_id.to_owned(),
            name: (!name.is_empty()).then(|| String::from_utf8_lossy(&name).into_owned()),
            eligible,
            folder,
            working_directory,
            activity: None,
            unread: false,
            mode,
            topic: None,
        });
        candidates.push(candidate);
    }
    if with_signals && signals.is_none() {
        return None;
    }
    // A blocked show-options guard leaves no trailer. Otherwise, separate the
    // optional escaped topic line without interpreting any raw signal line breaks.
    let mut topics = None;
    if with_topics && let Some(raw) = signals.filter(|raw| !raw.is_empty()) {
        let mut rest = raw;
        if let Some(raw) = raw.strip_prefix(b"@glowkin-pi-topics ") {
            let end = raw.iter().position(|&byte| byte == b'\n')?;
            topics = raw[..end]
                .strip_prefix(b"\"")
                .and_then(|value| value.strip_suffix(b"\""));
            rest = &raw[end + 1..];
        }
        signals = Some(rest.strip_prefix(b"end-topics\n")?);
    }
    if let Some((records, unread)) = signals.and_then(leased_signals) {
        let activities = pane_activities(records);
        let unread: HashSet<_> = unread_panes(unread).collect();
        let topics = topics.map(pane_topics).unwrap_or_default();
        for pane in &mut session.panes {
            let id = pane.pane_id.as_str();
            let activity = activities.get(id).copied().flatten();
            if pane.eligible {
                pane.activity = activity;
            }
            pane.unread = unread.contains(id);
            if activity.is_some() {
                pane.topic = topics.get(id).copied().flatten().map(str::to_owned);
            }
        }
    }
    Some((Workspace::Ready(session), candidates))
}

enum ModeHint {
    Terminal,
    Pi(String),
}

fn mode_hint(command: &[u8], marker: &[u8]) -> Option<ModeHint> {
    if command.is_empty() {
        return None;
    }
    let marker = std::str::from_utf8(marker).ok()?;
    if let Some(instance) = marker.strip_prefix("active:") {
        PiInstanceId::new(instance)?;
        return Some(ModeHint::Pi(instance.to_owned()));
    }
    if !marker.is_empty() {
        PiInstanceId::new(marker.strip_prefix("exited:")?)?;
    }
    Some(ModeHint::Terminal)
}

fn leased_signals(bytes: &[u8]) -> Option<(&str, &str)> {
    // Receiver format: expiry|pane:label|pane=source-and-event|...|+pane_+pane_...
    let (lease, rest) = std::str::from_utf8(bytes)
        .ok()?
        .trim_end()
        .split_once('|')?;
    if !lease.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let expiry: u64 = lease.parse().ok()?;
    if expiry <= SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs() {
        return None;
    }
    if let Some((records, unread)) = rest.split_once("|+") {
        return Some((records, unread));
    }
    Some((rest.strip_suffix('|')?, ""))
}

fn unread_panes(tail: &str) -> impl Iterator<Item = &str> {
    tail.split('+')
        .filter_map(|marker| marker.strip_suffix('_').filter(|pane| valid_pane_id(pane)))
}

fn valid_pane_id(pane: &str) -> bool {
    pane.strip_prefix('%').is_some_and(|id| {
        !id.is_empty() && id.len() <= 10 && id.bytes().all(|byte| byte.is_ascii_digit())
    })
}

fn pane_activities(records: &str) -> HashMap<&str, Option<PaneActivity>> {
    let mut activities = HashMap::new();
    for (pane, label) in records
        .split('|')
        .filter_map(|record| record.split_once(':'))
    {
        if !valid_pane_id(pane) {
            continue;
        }
        let activity = match label {
            "busy" => Some(PaneActivity::Busy),
            "idle" => Some(PaneActivity::Idle),
            "done" => Some(PaneActivity::Done),
            "needs_input" => Some(PaneActivity::NeedsInput),
            "permission" => Some(PaneActivity::Permission),
            _ => None,
        };
        // A duplicate record has no unambiguous current activity.
        activities
            .entry(pane)
            .and_modify(|value| *value = None)
            .or_insert(activity);
    }
    activities
}

fn pane_topics(bytes: &[u8]) -> HashMap<&str, Option<&str>> {
    // Receiver format: |pane_topic|pane_topic|...|. No allowed topic needs tmux unescaping.
    let mut topics = HashMap::new();
    let Some(records) = bytes
        .strip_prefix(b"|")
        .and_then(|rest| rest.strip_suffix(b"|"))
    else {
        return topics;
    };
    for record in records.split(|&byte| byte == b'|') {
        let Some(separator) = record.iter().position(|&byte| byte == b'_') else {
            continue;
        };
        let Ok(pane) = std::str::from_utf8(&record[..separator]) else {
            continue;
        };
        if !valid_pane_id(pane) {
            continue;
        }
        let topic = std::str::from_utf8(&record[separator + 1..])
            .ok()
            .filter(|topic| {
                !topic.is_empty()
                    && topic.len() <= 64
                    && topic.chars().all(|c| {
                        c.is_alphabetic()
                            || c.is_numeric()
                            || matches!(c, ' ' | '.' | '_' | '/' | '-')
                    })
            });
        topics
            .entry(pane)
            .and_modify(|value| *value = None)
            .or_insert(topic);
    }
    topics
}

fn read_quoted_field(mut bytes: &[u8]) -> Option<(Vec<u8>, &[u8])> {
    // tmux's q modifier prefixes shell specials (including backslash, LF and
    // tab) with a backslash, leaving other bytes intact. Decode before UTF-8
    // conversion and treat only unescaped tabs as delimiters.
    let mut value = Vec::new();
    while let Some((&byte, rest)) = bytes.split_first() {
        bytes = rest;
        match byte {
            b'\t' => return Some((value, bytes)),
            b'\n' => return None,
            b'\\' => {
                let (&escaped, rest) = bytes.split_first()?;
                if !b"|&;<>(){}$`\\\"'*?[# =%\n\t".contains(&escaped) {
                    return None;
                }
                value.push(escaped);
                bytes = rest;
            }
            _ => value.push(byte),
        }
    }
    None
}

fn is_observed_absolute_path(path: &[u8]) -> bool {
    // Linux tmux reads at most PATH_MAX bytes from procfs. A path at that
    // limit may be truncated. A deleted cwd has an ambiguous kernel suffix.
    path.starts_with(b"/") && path.len() < 4096 && !path.ends_with(b" (deleted)")
}

fn display_safe_path_text(bytes: &[u8]) -> Option<&str> {
    let text = std::str::from_utf8(bytes).ok()?;
    (!text
        .chars()
        .any(|ch| ch.is_control() || matches!(ch, '\u{2028}' | '\u{2029}')))
    .then_some(text)
}

fn folder_name(path: &[u8]) -> Option<&str> {
    if !is_observed_absolute_path(path) {
        return None;
    }
    let basename = if path == b"/" {
        path
    } else {
        path.rsplit(|&byte| byte == b'/').next()?
    };
    display_safe_path_text(basename).filter(|name| !name.trim().is_empty())
}

fn quote_tmux_argument(arg: &OsStr) -> String {
    // Octal escapes in a tmux double-quoted token decode to literal bytes, not syntax.
    let mut quoted = String::from("\"");
    for byte in arg.as_bytes() {
        write!(&mut quoted, "\\{byte:03o}").unwrap();
    }
    quoted.push('"');
    quoted
}

#[cfg(test)]
mod tests {
    use std::{
        os::unix::process::ExitStatusExt,
        process::{ExitStatus, Output},
    };

    use super::*;

    #[test]
    fn inventories_nonempty_commands_and_keeps_unverified_pi_unknown() {
        let marker = "0123456789abcdef0123456789abcdef";
        let rows = format!(
            "1\t2\t$3\twork\n\
             shell\t/first\tbash\t\t@1\t%1\t1\n\
             exited\\ Pi\t/second\tnode\texited:{marker}\t@2\t%2\t1\n\
             non-shell\t/first\tsleep\t\t@3\t%3\t1\n\
             bad\\ marker\t/first\tnode\tactive:broken\t@4\t%4\t1\n\
             pi\\ candidate\t/first\tnode\tactive:{marker}\t@5\t%5\t1\n\
             blocked\\ sibling\t/first\tsleep\t\t@5\t%6\t0\n\
             dead\t\t\tactive:{marker}\t@7\t%7\t1\n"
        );
        let (Workspace::Ready(session), candidates) =
            parse_inventory(rows.as_bytes(), true, false, true, false).unwrap()
        else {
            panic!("expected a ready workspace");
        };
        assert_eq!(session.panes[0].folder.as_ref().unwrap().name, "first");
        assert_eq!(session.panes[1].folder.as_ref().unwrap().name, "second");
        assert!(
            session.panes[..3]
                .iter()
                .all(|w| matches!(w.mode, Some(PaneMode::Terminal)))
        );
        assert!(session.panes[3..].iter().all(|w| w.mode.is_none()));
        assert_eq!(
            candidates,
            [None, None, None, None, Some(marker.to_owned()), None, None]
        );
    }

    #[test]
    fn requires_proof_of_exact_eligibility_before_reporting_marker_absence() {
        let parse = |stdout: &[u8]| {
            parse_pi_chat_marker(Output {
                status: ExitStatus::from_raw(0),
                stdout: stdout.to_vec(),
                stderr: vec![],
            })
        };
        assert_eq!(parse(b"eligible\n"), Ok(None));
        assert_eq!(parse(b"eligible\n\n"), Ok(Some(String::new())));
        assert_eq!(
            parse(b"eligible\nactive:123\n"),
            Ok(Some("active:123".into()))
        );
        assert_eq!(parse(b"stale\n"), Err(PiChatError::Conflict));
        assert_eq!(parse(b""), Err(PiChatError::Uncertain));
        assert_eq!(parse(b"eligible\nactive:123"), Err(PiChatError::Uncertain));
        assert_eq!(parse(b"eligible\n\xff\n"), Err(PiChatError::Uncertain));
    }
}
