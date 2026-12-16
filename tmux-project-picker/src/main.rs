mod picker;
mod popup;
mod tmux;

use std::{env, io, path::PathBuf, process::ExitCode};

use picker::Picker;
use tmux::{Tmux, parse_id};

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(error) => {
            eprintln!(
                "glowkin-tmux-project-picker: {}",
                popup::safe_text(&error.to_string())
            );
            ExitCode::FAILURE
        }
    }
}

fn run() -> io::Result<()> {
    fn env_path(key: &str) -> io::Result<PathBuf> {
        env::var_os(key)
            .filter(|value| !value.is_empty())
            .map(PathBuf::from)
            .ok_or_else(|| io::Error::other(format!("missing {key}")))
    }

    fn env_id(key: &str, prefix: u8) -> io::Result<u32> {
        env::var(key)
            .ok()
            .and_then(|value| parse_id(value.as_bytes(), prefix))
            .ok_or_else(|| io::Error::other(format!("invalid or missing {key}")))
    }

    let socket = env_path("GLOWKIN_PICKER_SOCKET")?;
    let session = env_id("GLOWKIN_PICKER_SESSION", b'$')?;
    let opening_pane = env_id("GLOWKIN_PICKER_PANE", b'%')?;
    let home = env_path("HOME")?;
    if !home.is_absolute() {
        return Err(io::Error::other("HOME must be absolute"));
    }

    let tmux = Tmux::new(socket, session);
    let mut picker = Picker::new(tmux.panes()?, &home.join("workspace"), opening_pane);
    if let Some(target) = popup::pick(&mut picker)? {
        tmux.focus(target)?;
    }
    Ok(())
}
