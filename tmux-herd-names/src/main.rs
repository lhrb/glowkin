use std::env;
use std::ffi::OsString;
use std::process::{Command, ExitCode};

const HERD: &[&str] = &[
    "Pip", "Moss", "Fern", "Wisp", "Clover", "Tansy", "Bramble", "Moth", "Fawn", "Lark", "Finch",
    "Wren", "Otter", "Newt", "Nettle", "Thistle",
];
const PANE_NAME: &str = "@glowkin-name";
const TOKEN: &str = "@glowkin-herd-token";
const SAVED_TITLE: &str = "@glowkin-herd-title";
const SAVED_ALLOW_TITLE: &str = "@glowkin-herd-allow-title";
const OWNER: &str = "@glowkin-herd-window-owner";
const WINDOW_NAME: &str = "@glowkin-herd-window-name";
const SAVED_FORMAT: &str = "@glowkin-herd-window-format";
const AUTO: &str = "automatic-rename";
const AUTO_FORMAT: &str = "automatic-rename-format";
const ALLOW_TITLE: &str = "allow-set-title";

fn main() -> ExitCode {
    let args: Vec<_> = env::args_os().skip(1).collect();
    match run(&args) {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::FAILURE,
        Err(error) => {
            eprintln!("tmux-herd-names: {error}");
            ExitCode::FAILURE
        }
    }
}

fn run(args: &[OsString]) -> std::io::Result<bool> {
    let [action, socket, pane, generation, token] = args else {
        return Ok(false);
    };
    let path = socket.as_encoded_bytes();
    if path.len() < 2 || !path.starts_with(b"/") || path.contains(&0) || path.contains(&b'\n') {
        return Ok(false);
    }
    let Some((pane, id)) = pane.to_str().and_then(pane_id) else {
        return Ok(false);
    };
    let Some(generation) = generation.to_str().filter(|value| valid_generation(value)) else {
        return Ok(false);
    };
    let Some(token) = token.to_str().filter(|value| valid_token(value)) else {
        return Ok(false);
    };

    let (guard, commands) = match action.to_str() {
        Some("start") => ("#{==:#{pane_dead},0}".into(), start(pane, id, token)),
        Some("stop") => (format!("#{{==:{},{token}}}", local('p', TOKEN)), stop(pane)),
        _ => return Ok(false),
    };
    let guard = format!(
        "#{{&&:#{{==:#{{pane_id}},{pane}}},#{{&&:#{{==:#{{pid}}-#{{start_time}},{generation}}},{guard}}}}}"
    );
    // The guard, roster scan and changes share a tmux queue with no asynchronous commands.
    Ok(Command::new("tmux")
        .args(["-N", "-u", "-S"])
        .arg(socket)
        .args(["if-shell", "-F", "-t", pane, &guard, &commands])
        .status()?
        .success())
}

fn start(pane: &str, id: u32, token: &str) -> String {
    // Pane IDs are unique on this server, including after a pane move.
    let pane_name = local('p', PANE_NAME);
    let choice = HERD.iter().rev().fold(
        format!("{}-{}", HERD[0], u64::from(id) + 1),
        |rest, name| {
            let taken = format!("#{{S:#{{W:#{{P:#{{?#{{==:{pane_name},{name}}},1,}}}}}}}}");
            format!("#{{?{taken},{rest},{name}}}")
        },
    );
    let allow_title = local('p', ALLOW_TITLE);
    let claim = claim_window(pane);
    let new_registration = format!(
        "set-option -pF -t {pane} {SAVED_TITLE} '#{{pane_title}}' ; \
         set-option -pF -t {pane} {SAVED_ALLOW_TITLE} '{allow_title}' ; \
         set-option -p -t {pane} {ALLOW_TITLE} off ; \
         set-option -pF -t {pane} {PANE_NAME} '{choice}' ; \
         select-pane -t {pane} -T '{pane_name}' ; {claim}"
    );
    // Replacing a registration keeps its name and original title, and invalidates the old stop.
    let registered = local('p', TOKEN);
    let create = when(pane, &format!("#{{==:{registered},}}"), &new_registration);
    format!("{create} ; set-option -p -t {pane} {TOKEN} {token}")
}

fn stop(pane: &str) -> String {
    let name = local('p', PANE_NAME);
    let title = when(
        pane,
        &format!("#{{==:#{{pane_title}},{name}}}"),
        &format!("select-pane -t {pane} -T '#{{{SAVED_TITLE}}}'"),
    );
    let allow_title = restore(pane, 'p', ALLOW_TITLE, SAVED_ALLOW_TITLE);
    let window = release_window(pane);
    format!(
        "{title} ; {allow_title} ; \
         set-option -pqu -t {pane} {PANE_NAME} ; \
         set-option -pqu -t {pane} {TOKEN} ; \
         set-option -pqu -t {pane} {SAVED_TITLE} ; \
         set-option -pqu -t {pane} {SAVED_ALLOW_TITLE} ; {window}"
    )
}

fn claim_window(pane: &str) -> String {
    let owner = local('w', OWNER);
    let had_format = has_local('w', AUTO_FORMAT);
    let save = when(
        pane,
        &had_format,
        &format!("set-option -wF -t {pane} {SAVED_FORMAT} '#{{{AUTO_FORMAT}}}'"),
    );
    let name = local('p', PANE_NAME);
    let format = local('w', WINDOW_NAME);
    let refresh = refresh_auto_name(pane);
    let commands = format!(
        "{save} ; set-option -w -t {pane} {OWNER} {pane} ; \
         set-option -wF -t {pane} {WINDOW_NAME} '{name}' ; \
         set-option -w -t {pane} {AUTO_FORMAT} '{format}' ; {refresh}"
    );
    when(
        pane,
        &format!("#{{&&:#{{{AUTO}}},#{{==:{owner},}}}}"),
        &commands,
    )
}

fn release_window(pane: &str) -> String {
    let owner = local('w', OWNER);
    let herd_format = local('w', WINDOW_NAME);
    // Compare the raw local format with the literal herd format, not its expansion.
    let still_ours = format!("#{{==:{},#{{l:{herd_format}}}}}", local('w', AUTO_FORMAT));
    let owned = when(
        pane,
        &still_ours,
        &format!(
            "{} ; {}",
            restore(pane, 'w', AUTO_FORMAT, SAVED_FORMAT),
            when(pane, &format!("#{{{AUTO}}}"), &refresh_auto_name(pane)),
        ),
    );
    let cleanup = format!(
        "{owned} ; set-option -wqu -t {pane} {OWNER} ; \
         set-option -wqu -t {pane} {WINDOW_NAME} ; set-option -wqu -t {pane} {SAVED_FORMAT}"
    );

    let registered = local('p', TOKEN);
    let name = local('p', PANE_NAME);
    let first = |field: &str| {
        format!(
            "#{{s/[|].*//:#{{P:#{{?#{{&&:#{{==:#{{pane_dead}},0}},#{{&&:{registered},{name}}}}},{field}|,}}}}}}"
        )
    };
    let next = first("#{pane_id}");
    let next_name = first(&name);
    let handoff = format!(
        "set-option -wF -t {pane} {OWNER} '{next}' ; \
         set-option -wF -t {pane} {WINDOW_NAME} '{next_name}' ; {}",
        refresh_auto_name(pane),
    );
    let update = format!(
        "if-shell -F -t {pane} '#{{&&:#{{{AUTO}}},#{{&&:{still_ours},{next}}}}}' \
         {{ {handoff} }} {{ {cleanup} }}"
    );
    when(pane, &format!("#{{==:{owner},{pane}}}"), &update)
}

fn refresh_auto_name(pane: &str) -> String {
    // tmux 3.8 does not recalculate an idle window's name on a format change alone.
    // Re-enabling automatic naming requests an update; do not make an inherited value local.
    format!(
        "if-shell -F -t {pane} '{}' \
         {{ set-option -w -t {pane} {AUTO} off ; set-option -w -t {pane} {AUTO} on }} \
         {{ set-option -w -t {pane} {AUTO} off ; set-option -wu -t {pane} {AUTO} }}",
        has_local('w', AUTO),
    )
}

fn when(pane: &str, condition: &str, commands: &str) -> String {
    format!("if-shell -F -t {pane} '{condition}' {{ {commands} }}")
}

fn restore(pane: &str, scope: char, option: &str, saved: &str) -> String {
    format!(
        "if-shell -F -t {pane} '{}' {{ set-option -{scope}F -t {pane} {option} '#{{{saved}}}' }} \
         {{ set-option -{scope}qu -t {pane} {option} }}",
        if scope == 'w' {
            has_local(scope, saved)
        } else {
            local(scope, saved)
        },
    )
}

fn local(scope: char, option: &str) -> String {
    local_option(scope, option, "#{option_value}")
}

fn has_local(scope: char, option: &str) -> String {
    local_option(scope, option, "1")
}

fn local_option(scope: char, option: &str, result: &str) -> String {
    format!("#{{O/{scope}:#{{?#{{==:#{{option_name}},{option}}},{result},}}}}")
}

fn pane_id(value: &str) -> Option<(&str, u32)> {
    let id = value.strip_prefix('%')?;
    if id.len() > 10 || !id.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    Some((value, id.parse().ok()?))
}

fn valid_generation(value: &str) -> bool {
    value.split_once('-').is_some_and(|(pid, start)| {
        positive_decimal(pid)
            && pid.parse::<u32>().is_ok()
            && positive_decimal(start)
            && start.parse::<u64>().is_ok()
    })
}

fn positive_decimal(value: &str) -> bool {
    !value.is_empty() && !value.starts_with('0') && value.bytes().all(|byte| byte.is_ascii_digit())
}

fn valid_token(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}
