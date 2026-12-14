use std::env;
use std::ffi::OsString;
use std::process::{Command, ExitCode};

const HERD: &[&str] = &[
    "Pip", "Moss", "Fern", "Wisp", "Clover", "Tansy", "Bramble", "Moth", "Fawn", "Lark", "Finch",
    "Wren", "Otter", "Newt", "Nettle", "Thistle",
];
const PANE_NAME: &str = "@glowkin-name";
const LOCAL_PANE_NAME: &str = "#{O/p:#{?#{==:#{option_name},@glowkin-name},#{option_value},}}";
const LOCAL_MARKER: &str = "#{O/p:#{?#{==:#{option_name},@glowkin-chat},#{option_value},}}";

fn main() -> ExitCode {
    let args: Vec<_> = env::args_os().skip(1).collect();
    match assign(&args) {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::FAILURE,
        Err(error) => {
            eprintln!("tmux-herd-names: {error}");
            ExitCode::FAILURE
        }
    }
}

fn assign(args: &[OsString]) -> std::io::Result<bool> {
    let [socket, pane, generation, marker] = args else {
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
    let Some(marker) = marker.to_str().filter(|value| active_marker(value)) else {
        return Ok(false);
    };

    let guard = [
        format!("#{{==:#{{pane_id}},{pane}}}"),
        format!("#{{==:#{{pid}}-#{{start_time}},{generation}}}"),
        format!("#{{==:{LOCAL_MARKER},{marker}}}"),
        "#{==:#{pane_dead},0}".into(),
        format!("#{{==:{LOCAL_PANE_NAME},}}"),
    ]
    .into_iter()
    .reduce(|left, right| format!("#{{&&:{left},{right}}}"))
    .expect("nonempty guard");

    // Pane IDs are unique on this server, including after a pane move.
    let choice = HERD.iter().rev().fold(
        format!("{}-{}", HERD[0], u64::from(id) + 1),
        |rest, name| format!("#{{?{},{rest},{name}}}", pane_taken(name)),
    );
    let assign = format!("set-option -pF -t {pane} {PANE_NAME} '{choice}'");

    // Keep the guard, scan and write on one tmux queue with no wait between them.
    Ok(Command::new("tmux")
        .args(["-N", "-S"])
        .arg(socket)
        .args(["if-shell", "-F", "-t", pane, &guard, &assign])
        .status()?
        .success())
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

fn active_marker(value: &str) -> bool {
    value.strip_prefix("active:").is_some_and(|nonce| {
        nonce.len() == 32
            && nonce
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    })
}

fn pane_taken(name: &str) -> String {
    format!("#{{S:#{{W:#{{P:#{{?#{{==:{LOCAL_PANE_NAME},{name}}},1,}}}}}}}}")
}
