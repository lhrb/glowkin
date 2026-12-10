use std::{
    collections::{HashMap, HashSet},
    ffi::{CString, OsStr},
    fmt::Write,
    io,
    os::unix::ffi::OsStrExt,
    path::PathBuf,
    process::Stdio,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use futures_util::{StreamExt, stream};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    process::Command,
    sync::Semaphore,
    time::timeout,
};

use super::{
    CloseError, Folder, InputError, LiteralText, OpenError, PaneActivity, PaneInput,
    PaneInputCommand, PaneKey, PaneMode, PaneTarget, PiChatError, PiInstanceId, ReadError, Session,
    Target, UnreadToken, Window, Workspace, read_pi_chat,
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
const PANE_READ_ELIGIBLE: &str = "#{&&:#{==:#{window_panes},1},#{==:#{after-capture-pane},}}";
const FOLDER_FIELD: &str =
    "#{?#{&&:#{==:#{window_panes},1},#{==:#{pane_dead},0}},#{q:pane_current_path},}\t";
const MODE_FIELDS: &str =
    "#{?#{==:#{pane_dead},0},#{q:pane_current_command},}\t#{q:@glowkin-chat}\t";
const MODE_BUDGET: Duration = Duration::from_millis(400);

pub(crate) struct Tmux {
    socket: Option<PathBuf>,
    slots: Semaphore,
    mode_slots: Semaphore,
}

impl Tmux {
    pub(crate) fn new(socket: Option<PathBuf>) -> Self {
        Self {
            socket,
            slots: Semaphore::new(4),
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
                .list_windows(true, true, with_signals, with_modes, with_topics)
                .await
                && out.status.success()
                && let Some((mut workspace, candidates)) = parse_inventory_with_metadata(
                    &out.stdout,
                    with_signals,
                    with_modes,
                    with_topics,
                )
            {
                if let Workspace::Ready(session) = &mut workspace {
                    self.verify_modes(session, candidates).await;
                }
                return workspace;
            }
        }
        // Folder failures (including output overflow) must not cost pane IDs.
        let (out, has_panes) = match self.list_windows(true, false, false, false, false).await {
            Err(error) if error.kind() == io::ErrorKind::FileTooLarge => {
                // Optional pane IDs must not displace a previously listable inventory.
                (
                    self.list_windows(false, false, false, false, false).await,
                    false,
                )
            }
            out => (out, true),
        };
        match out {
            Ok(out) if out.status.success() => {
                parse_inventory(&out.stdout, has_panes).unwrap_or(Workspace::Unavailable)
            }
            _ => Workspace::Unavailable,
        }
    }

    async fn verify_modes(&self, session: &mut Session, candidates: Vec<Option<String>>) {
        let session_target = session.target;
        let candidates: Vec<_> = session
            .windows
            .iter()
            .zip(candidates)
            .enumerate()
            .filter_map(|(index, (window, candidate))| {
                let target = PaneTarget {
                    session: session_target,
                    window_id: window.id.strip_prefix('@')?.parse().ok()?,
                    pane_id: window.pane_id.as_deref()?.strip_prefix('%')?.parse().ok()?,
                };
                Some((index, target, candidate?))
            })
            .collect();
        // A slow or unreachable Pi instance must not hold up the workspace inventory.
        let mut probes = stream::iter(candidates)
            .map(|(index, target, instance)| async move {
                let instance = PiInstanceId::new(&instance)?;
                let _slot = self.mode_slots.acquire().await.ok()?;
                read_pi_chat(self, target, Some(instance), false, false, false, false)
                    .await
                    .ok()?;
                Some(index)
            })
            .buffer_unordered(4);
        let _ = timeout(MODE_BUDGET, async {
            while let Some(index) = probes.next().await {
                if let Some(index) = index {
                    session.windows[index].mode = Some(PaneMode::Pi);
                }
            }
        })
        .await;
    }

    async fn list_windows(
        &self,
        has_panes: bool,
        with_folders: bool,
        with_signals: bool,
        with_modes: bool,
        with_topics: bool,
    ) -> io::Result<std::process::Output> {
        let folder_field = if with_folders { FOLDER_FIELD } else { "" };
        let mode_fields = if with_modes { MODE_FIELDS } else { "" };
        let pane_field = if has_panes {
            format!("#{{?{PANE_READ_ELIGIBLE},#{{pane_id}},}}\t")
        } else {
            String::new()
        };
        let unread_panes_field = if with_signals {
            "#{P:#{pane_id} }\t"
        } else {
            ""
        };
        let active_pane_field = if with_topics { "#{pane_id}\t" } else { "" };
        // list-commands expands inventory without after-list-windows or after-display-message hooks.
        let rows = format!(
            "#{{S:#{{W:{unread_panes_field}{active_pane_field}{folder_field}{mode_fields}#{{pid}}\t#{{start_time}}\t#{{session_id}}\t#{{window_id}}\t{pane_field}#{{session_name}}\t#{{window_name}}\n}}}}"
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
        let guard = format!(
            "#{{&&:#{{==:#{{server_sessions}},1}},#{{&&:#{{==:#{{session_id}},{id}}},#{{==:#{{pid}}-#{{start_time}},{}-{}}}}}}}",
            target.server_pid, target.server_start,
        );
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

    pub(crate) async fn close_window(
        &self,
        target: PaneTarget,
        instance: Option<PiInstanceId<'_>>,
    ) -> Result<(), CloseError> {
        let (window, _, mut guard) = pane_window_selection(&target);
        // Fail closed on tmux versions without scoped option loops (before 3.8).
        let scoped_options = "#{==:#{O/gs:#{?#{==:#{option_name},base-index},1,}},1}";
        let close_hooks = no_close_hooks(
            "command-error|window-unlinked|window-closed|window-unzoomed|window-layout-changed|\
             window-resized|pane-resized|pane-focus-in|pane-focus-out|pane-mode-changed|\
             pane-mode-exited|pane-exited|marked-pane-changed",
        );
        let switch_hooks = no_close_hooks("session-window-changed");
        let session_hooks =
            no_close_hooks("session-closed|client-session-changed|client-detached|client-closed");
        let last_window = "#{==:#{session_windows},1}";
        for check in [
            scoped_options.to_owned(),
            close_hooks,
            format!(
                "#{{?{last_window},{session_hooks},#{{||:#{{==:#{{window_active}},0}},{switch_hooks}}}}}"
            ),
        ] {
            guard = format!("#{{&&:{guard},{check}}}");
        }
        // Never close a plain terminal or accept an inherited registration. Chat also
        // binds to the original Pi instance, not a replacement in the same window.
        let marker = "#{O/p:#{?#{==:#{option_name},@glowkin-chat},#{option_value},}}";
        let registered = match instance {
            Some(instance) => format!("#{{==:{marker},active:{}}}", instance.as_str()),
            None => format!("#{{m/r:^active:{}$,{marker}}}", "[0-9a-f]".repeat(32)),
        };
        guard = format!("#{{&&:{guard},#{{&&:#{{==:#{{pane_dead}},0}},{registered}}}}}");
        // The guard and fixed kill run in one queue. list-commands still works
        // after the last window destroys the session and has no after hook.
        let script = format!(
            "if-shell -F -t '{window}' '{guard}' {{ \
                kill-window -t '{window}'; list-commands -F closed kill-window \
            }} {{ list-commands -F stale kill-window }}\n"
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
        let launcher = pi_launcher().ok_or(OpenError::Unavailable)?;
        let (window, _, guard) = pane_window_selection(&target);
        let guard = format!("#{{&&:{guard},#{{==:#{{pane_dead}},0}}}}");
        // Read the same PC-local cwd used for folder grouping, without firing a hook.
        let format = format!("anchor\t#{{S:#{{W:#{{?{guard},#{{q:pane_current_path}}\t,}}}}}}");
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
        let check = quote_tmux_argument(OsStr::from_bytes(&check));
        let sid = target.session.session_id;
        let cwd = quote_tmux_argument(OsStr::from_bytes(&path));
        let launcher = quote_tmux_argument(launcher.as_os_str());
        // -c expands tmux formats and tmux can fall back if its chdir fails. Instead
        // pass cwd as literal argv and exec only after an exact physical chdir.
        let script = format!(
            "if-shell -F -t '{window}' {check} {{ \
                new-window -d -P -F opened -t '${sid}:' -c / /bin/sh -c \
                'CDPATH= cd -P -- \"$1\" && [ \"$PWD\" = \"$1\" ] || exit 1; exec \"$2\"' glowkin {cwd} {launcher} \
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
            (true, b"opened\n", b"") => Ok(()),
            (true, b"stale\n", b"") => Err(OpenError::Unavailable),
            (false, b"", error) if no_server(&String::from_utf8_lossy(error)) => {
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
        let (window, pane, guard) = pane_read_selection(&target);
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
            .run(&["if-shell", "-F", "-t", &window, &guard, &branch])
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
        let (window, pane, guard) = pane_read_selection(target);
        // Run the guard and the pane-local option read synchronously in one queue.
        // Without -A, show-options -p cannot return an inherited window option.
        // Do not fire after-show-options hooks. list-commands has no such hook.
        let script = format!(
            "if-shell -F -t '{window}' '{guard}' {{\n\
                if-shell -F -t '{window}' '#{{==:#{{after-show-options}},}}' {{\n\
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
        let (_, pane, guard) = pane_window_selection(target);
        let guard = format!("#{{&&:{guard},#{{==:#{{pane_dead}},0}}}}");
        // Inspect the exact live pane and read its pane-local marker in one queue.
        // list-commands prints the cwd without invoking a display-message hook.
        let format = format!("anchor\t#{{S:#{{W:#{{?{guard},#{{q:pane_current_path}}\t,}}}}}}");
        let script = format!(
            "list-commands -F '{format}' show-options\n\
             if-shell -F '#{{S:#{{W:#{{?{guard},1,}}}}}}' {{\n\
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
        let (window, pane, mut guard) = pane_read_selection(&target);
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
        // Do not write back a copy that could resurrect another pane's dot.
        let clear = format!("set-option -sF {SIGNALS} '#{{s/[+]{pane}_//:{SIGNALS}}}'");
        let out = self
            .run(&["if-shell", "-F", "-t", &window, &guard, &clear])
            .await?;
        if out.status.success() && out.stderr.is_empty() {
            Ok(())
        } else {
            Err(io::Error::other("could not acknowledge Pi unread marker"))
        }
    }

    pub(crate) async fn send_input(&self, command: PaneInputCommand) -> Result<(), InputError> {
        let PaneInputCommand { target, input } = command;
        let (window, pane, mut guard) = pane_window_selection(&target);
        // Require explicit zeroes (missing flags expand to empty).
        for check in [
            "#{==:#{pane_in_mode},0}",
            "#{==:#{pane_dead},0}",
            "#{==:#{pane_input_off},0}",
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
            "if-shell -F -t '{window}' \"{guard}\" {{ {send}; list-commands -F sent send-keys }} {{ list-commands -F rejected send-keys }}\n"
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

fn pane_read_selection(target: &PaneTarget) -> (String, String, String) {
    let (window, pane, guard) = pane_window_selection(target);
    (
        window,
        pane,
        format!("#{{&&:{guard},#{{==:#{{after-capture-pane}},}}}}"),
    )
}

fn pane_window_selection(target: &PaneTarget) -> (String, String, String) {
    let session = &target.session;
    let sid = format!("${}", session.session_id);
    let wid = format!("@{}", target.window_id);
    let pane = format!("%{}", target.pane_id);
    // Resolve the window in its session, not by a global %pane lookup. In a
    // single-pane window the format's pane is the only possible exact match.
    // if-shell can fall back to its client context if -t does not resolve.
    let checks = [
        "#{==:#{server_sessions},1}".to_owned(),
        format!(
            "#{{==:#{{pid}}-#{{start_time}},{}-{}}}",
            session.server_pid, session.server_start
        ),
        format!("#{{==:#{{session_id}},{sid}}}"),
        format!("#{{==:#{{window_id}},{wid}}}"),
        "#{==:#{window_panes},1}".to_owned(),
        format!("#{{==:#{{pane_id}},{pane}}}"),
    ];
    let guard = checks
        .into_iter()
        .reduce(|left, right| format!("#{{&&:{left},{right}}}"))
        .unwrap();
    (format!("{sid}:{wid}"), pane, guard)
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

fn parse_inventory(bytes: &[u8], has_panes: bool) -> Option<Workspace> {
    let text = String::from_utf8_lossy(bytes);
    if let Some(count) = text.strip_prefix("count ") {
        return match count.trim_end().parse::<u32>().ok()? {
            0 => Some(Workspace::NoSession),
            2.. => Some(Workspace::MultipleSessions),
            _ => None,
        };
    }
    // tmux rejects control characters in session and window names.
    let columns = if has_panes { 7 } else { 6 };
    let mut rows = text.lines().map(|row| row.splitn(columns, '\t'));
    let mut first = rows.next()?;
    let pid = first.next()?;
    let start = first.next()?;
    let session_id = first.next()?;
    let mut windows = Vec::new();
    let mut push_window = |mut row: std::str::SplitN<'_, char>| {
        let id = row.next()?;
        id.strip_prefix('@')?.parse::<u32>().ok()?;
        let pane = if has_panes { row.next()? } else { "" };
        let pane_id = if pane.is_empty() {
            None
        } else {
            pane.strip_prefix('%')?.parse::<u32>().ok()?;
            Some(pane.to_owned())
        };
        let session_name = row.next()?;
        windows.push(Window {
            id: id.to_owned(),
            name: row.next()?.to_owned(),
            pane_id,
            folder: None,
            activity: None,
            unread: false,
            mode: None,
            topic: None,
        });
        Some(session_name.to_owned())
    };
    let name = push_window(first)?;
    for mut row in rows {
        if row.next()? != pid
            || row.next()? != start
            || row.next()? != session_id
            || push_window(row)? != name
        {
            return None;
        }
    }
    Some(Workspace::Ready(Session {
        target: Target {
            session_id: session_id.strip_prefix('$')?.parse().ok()?,
            server_pid: pid.parse().ok()?,
            server_start: start.parse().ok()?,
        },
        name,
        windows,
    }))
}

fn parse_inventory_with_metadata(
    mut bytes: &[u8],
    with_signals: bool,
    with_modes: bool,
    with_topics: bool,
) -> Option<(Workspace, Vec<Option<String>>)> {
    if bytes.starts_with(b"count ") {
        return Some((parse_inventory(bytes, true)?, Vec::new()));
    }
    let mut signals = None;
    let mut inventory = Vec::new();
    let mut folders = Vec::new();
    let mut modes = Vec::new();
    let mut pane_lists = Vec::new();
    let mut active_panes = Vec::new();
    let mut keys = HashMap::new();
    while !bytes.is_empty() {
        if with_signals && let Some(rest) = bytes.strip_prefix(b"signals\n") {
            signals = Some(rest);
            break;
        }
        if with_signals {
            let end = bytes.iter().position(|&byte| byte == b'\t')?;
            pane_lists.push(std::str::from_utf8(&bytes[..end]).ok()?);
            bytes = &bytes[end + 1..];
        }
        if with_topics {
            let end = bytes.iter().position(|&byte| byte == b'\t')?;
            active_panes.push(std::str::from_utf8(&bytes[..end]).ok()?);
            bytes = &bytes[end + 1..];
        }
        let (path, mut row) = read_quoted_field(bytes)?;
        if with_modes {
            let (command, rest) = read_quoted_field(row)?;
            let (marker, rest) = read_quoted_field(rest)?;
            modes.push(mode_hint(&command, &marker));
            row = rest;
        }
        let end = row.iter().position(|&byte| byte == b'\n')? + 1;
        inventory.extend_from_slice(&row[..end]);
        bytes = &row[end..];

        folders.push(folder_name(&path).map(str::to_owned).map(|name| {
            let next_key = keys.len();
            let key = *keys.entry(path).or_insert(next_key);
            Folder {
                key: key.to_string(),
                name,
            }
        }));
    }
    if with_signals && signals.is_none() {
        return None;
    }
    let Workspace::Ready(mut session) = parse_inventory(&inventory, true)? else {
        return None;
    };
    for (window, folder) in session.windows.iter_mut().zip(folders) {
        window.folder = folder;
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
        for (window, panes) in session.windows.iter_mut().zip(pane_lists) {
            window.activity = window
                .pane_id
                .as_deref()
                .and_then(|pane| activities.get(pane).copied().flatten());
            window.unread = panes
                .split_ascii_whitespace()
                .any(|pane| unread.contains(pane));
        }
        if let Some(topics) = topics {
            let topics = pane_topics(topics);
            for (window, pane) in session.windows.iter_mut().zip(active_panes) {
                if activities.get(pane).is_some_and(Option::is_some) {
                    window.topic = topics.get(pane).copied().flatten().map(str::to_owned);
                }
            }
        }
    }
    let candidates = session
        .windows
        .iter_mut()
        .zip(modes)
        .map(|(window, hint)| {
            window.pane_id.as_ref()?;
            match hint? {
                ModeHint::Terminal => {
                    window.mode = Some(PaneMode::Terminal);
                    None
                }
                ModeHint::Pi(instance) => Some(instance),
            }
        })
        .collect();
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
    let mut path = Vec::new();
    while let Some((&byte, rest)) = bytes.split_first() {
        bytes = rest;
        match byte {
            b'\t' => return Some((path, bytes)),
            b'\n' => return None,
            b'\\' => {
                let (&escaped, rest) = bytes.split_first()?;
                if !b"|&;<>(){}$`\\\"'*?[# =%\n\t".contains(&escaped) {
                    return None;
                }
                path.push(escaped);
                bytes = rest;
            }
            _ => path.push(byte),
        }
    }
    None
}

fn folder_name(path: &[u8]) -> Option<&str> {
    // Linux tmux reads at most PATH_MAX bytes from procfs. A path at that
    // limit may be truncated. A deleted cwd has an ambiguous kernel suffix.
    if !path.starts_with(b"/") || path.len() >= 4096 || path.ends_with(b" (deleted)") {
        return None;
    }
    let basename = if path == b"/" {
        path
    } else {
        path.rsplit(|&byte| byte == b'/').next()?
    };
    let name = std::str::from_utf8(basename).ok()?;
    (!name.trim().is_empty()
        && !name
            .chars()
            .any(|ch| ch.is_control() || matches!(ch, '\u{2028}' | '\u{2029}')))
    .then_some(name)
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
            "/first\tbash\t\t1\t2\t$3\t@1\t%1\twork\tshell\n\
             /second\tnode\texited:{marker}\t1\t2\t$3\t@2\t%2\twork\texited Pi\n\
             /first\tsleep\t\t1\t2\t$3\t@3\t%3\twork\tnon-shell\n\
             /first\tnode\tactive:broken\t1\t2\t$3\t@4\t%4\twork\tbad marker\n\
             /first\tnode\tactive:{marker}\t1\t2\t$3\t@5\t%5\twork\tpi candidate\n\
             /first\tsleep\t\t1\t2\t$3\t@6\t\twork\tsplit\n\
             \t\tactive:{marker}\t1\t2\t$3\t@7\t%7\twork\tdead\n"
        );
        let (Workspace::Ready(session), candidates) =
            parse_inventory_with_metadata(rows.as_bytes(), false, true, false).unwrap()
        else {
            panic!("expected a ready workspace");
        };
        assert_eq!(session.windows[0].folder.as_ref().unwrap().name, "first");
        assert_eq!(session.windows[1].folder.as_ref().unwrap().name, "second");
        assert!(
            session.windows[..3]
                .iter()
                .all(|w| matches!(w.mode, Some(PaneMode::Terminal)))
        );
        assert!(session.windows[3..].iter().all(|w| w.mode.is_none()));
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
