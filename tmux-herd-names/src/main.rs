use std::env;
use std::ffi::OsString;
use std::process::{Command, ExitCode};

const HERD: &[&str] = &[
    "Pip", "Moss", "Fern", "Wisp", "Clover", "Tansy", "Bramble", "Moth", "Fawn", "Lark", "Finch",
    "Wren", "Otter", "Newt", "Nettle", "Thistle",
];
const PANE_NAME: &str = "@glowkin-name";
const LOCAL_PANE_NAME: &str = "#{O/p:#{?#{==:#{option_name},@glowkin-name},#{option_value},}}";
const LOCAL_AUTO_RENAME: &str = "#{O/w:#{?#{==:#{option_name},automatic-rename},1,}}";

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
    let (socket, pane, window) = match args {
        [socket, pane] => (socket, pane, None),
        [socket, pane, window] => {
            let Some((window, _)) = tmux_id(window, '@') else {
                return Ok(false);
            };
            (socket, pane, Some(window))
        }
        _ => return Ok(false),
    };
    let Some((pane, id)) = tmux_id(pane, '%') else {
        return Ok(false);
    };

    // Pane IDs are unique on this server, including after a pane move.
    let choice = first_free(pane_taken, format!("{}-{}", HERD[0], id + 1));
    let assign = assign_pane(pane, &choice);
    let commands = if let Some(window) = window {
        let window_choice = first_free(window_taken, String::new());
        let preferred = prefer_new_window_name(window, &choice);
        let assign_preferred = assign_pane(pane, &preferred);
        // A local automatic-rename option means tmux got an explicit name
        // (or the window was already named). Ignore the inherited setting.
        format!(
            "if-shell -F -t {window} '#{{&&:#{{==:{LOCAL_AUTO_RENAME},}},#{{!=:{window_choice},}}}}' {{ \
                rename-window -t {window} '{window_choice}' ; {assign_preferred} \
            }} {{ {assign} }}"
        )
    } else {
        assign
    };

    // Select and set on one tmux command queue, without a shell or wait
    // between them. Concurrent hook clients cannot reserve the same label.
    Ok(Command::new("tmux")
        .arg("-S")
        .arg(socket)
        .args(["if-shell", "-F", "1", &commands])
        .status()?
        .success())
}

fn assign_pane(pane: &str, choice: &str) -> String {
    format!(
        "if-shell -F -t {pane} '#{{==:{LOCAL_PANE_NAME},}}' {{ \
            set-option -pF -t {pane} {PANE_NAME} '{choice}' \
        }}"
    )
}

fn prefer_new_window_name(window: &str, fallback: &str) -> String {
    let preferred = "#{window_name}";
    // Inside the server-wide scan, window_name would refer to each scanned
    // pane's window. Match the newly named window outside the scan instead.
    let taken: String = HERD
        .iter()
        .map(|name| format!("#{{?#{{==:{preferred},{name}}},{},}}", pane_taken(name)))
        .collect();
    let prefer = format!("#{{&&:#{{==:#{{window_id}},{window}}},#{{==:{taken},}}}}");
    format!("#{{?{prefer},{preferred},{fallback}}}")
}

fn tmux_id(value: &OsString, prefix: char) -> Option<(&str, u64)> {
    let value = value.to_str()?;
    let id = value.strip_prefix(prefix)?;
    if !id.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    // tmux IDs are unsigned ints. Widen before generating overflow labels.
    Some((value, u64::from(id.parse::<u32>().ok()?)))
}

fn first_free(taken: impl Fn(&str) -> String, fallback: String) -> String {
    HERD.iter().rev().fold(fallback, |rest, name| {
        format!("#{{?{},{rest},{name}}}", taken(name))
    })
}

fn pane_taken(name: &str) -> String {
    format!("#{{S:#{{W:#{{P:#{{?#{{==:{LOCAL_PANE_NAME},{name}}},1,}}}}}}}}")
}

fn window_taken(name: &str) -> String {
    format!("#{{S:#{{W:#{{?#{{==:#{{window_name}},{name}}},1,}}}}}}")
}
