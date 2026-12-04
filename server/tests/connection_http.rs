//! HTTP and process-lifetime contract, not a Pi/tmux integration test.
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{SocketAddr, TcpListener, TcpStream},
    process::{Child, Command, Stdio},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

use serde_json::Value;

const BRIDGE: &str = env!("CARGO_BIN_EXE_glowkin-bridge");
const SNAPSHOT: &str = "/v1/connection/snapshot";
const READ_CHAT: &str = "/v1/workspace/read-pi-chat";
const EDIT_DRAFT: &str = "/v1/workspace/edit-pi-draft";
const TIMEOUT: Duration = Duration::from_secs(3);

struct Process(Child);

impl Drop for Process {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn start_bridge() -> (Process, SocketAddr) {
    start_bridge_with(Command::new(BRIDGE).env("PATH", "/dev/null"))
}

fn start_bridge_with(command: &mut Command) -> (Process, SocketAddr) {
    let reservation = TcpListener::bind("127.0.0.1:0").unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let mut bridge = Process(
        command
            .args(["--port", &address.port().to_string()])
            .stdout(Stdio::piped())
            .spawn()
            .unwrap(),
    );
    let mut stdout = BufReader::new(bridge.0.stdout.take().unwrap());
    let (ready, started) = mpsc::channel();
    thread::spawn(move || {
        let mut line = String::new();
        let _ = ready.send(stdout.read_line(&mut line).map(|_| line));
    });
    assert_eq!(
        started.recv_timeout(TIMEOUT).unwrap().unwrap().trim(),
        format!("Bridge listening on {address}"),
    );
    (bridge, address)
}

fn request(address: SocketAddr, method: &str, path: &str) -> String {
    request_with_body(address, method, path, "", "")
}

fn request_with_body(
    address: SocketAddr,
    method: &str,
    path: &str,
    headers: &str,
    body: &str,
) -> String {
    let mut stream = TcpStream::connect_timeout(&address, TIMEOUT).unwrap();
    stream.set_read_timeout(Some(TIMEOUT)).unwrap();
    stream.set_write_timeout(Some(TIMEOUT)).unwrap();
    // Deliberately no credentials.
    write!(
        stream,
        "{method} {path} HTTP/1.1\r\nHost: {address}\r\nConnection: close\r\n{headers}\r\n{body}"
    )
    .unwrap();
    let mut response = String::new();
    stream.read_to_string(&mut response).unwrap();
    response
}

fn status(response: &str) -> u16 {
    response.split_whitespace().nth(1).unwrap().parse().unwrap()
}

fn revision(address: SocketAddr) -> String {
    let response = request(address, "GET", SNAPSHOT);
    assert_eq!(status(&response), 200);
    let (headers, body) = response.split_once("\r\n\r\n").unwrap();
    assert!(
        headers
            .lines()
            .any(|line| line.eq_ignore_ascii_case("content-type: application/json"))
    );
    assert!(
        headers
            .lines()
            .any(|line| line.eq_ignore_ascii_case("cache-control: no-store"))
    );
    let snapshot: Value = serde_json::from_str(body).unwrap();
    assert_eq!(snapshot["protocolVersion"].as_u64(), Some(1));
    let revision = snapshot["revision"].as_str().unwrap();
    assert!(!revision.is_empty());
    revision.to_owned()
}

#[test]
fn anonymous_snapshot_is_stable_until_restart() {
    let (bridge, address) = start_bridge();
    let first = revision(address);
    assert_eq!(revision(address), first);
    drop(bridge);
    let (_new_bridge, new_address) = start_bridge();
    assert_ne!(revision(new_address), first);
}

#[test]
fn snapshot_advertises_start_agent_without_tmux() {
    for (flag, enabled) in [
        ("--enable-start-agent", true),
        ("--enable-pane-input", false),
    ] {
        let (_bridge, address) =
            start_bridge_with(Command::new(BRIDGE).env("PATH", "/dev/null").arg(flag));
        let response = request(address, "GET", SNAPSHOT);
        assert_eq!(status(&response), 200);
        let (_, body) = response.split_once("\r\n\r\n").unwrap();
        let snapshot: Value = serde_json::from_str(body).unwrap();
        assert_eq!(
            snapshot["startAgentEnabled"].as_bool(),
            Some(enabled),
            "{flag}"
        );
    }
}

#[test]
fn rejects_unknown_routes_and_unsupported_methods() {
    let (_bridge, address) = start_bridge();
    for (method, path, expected) in [
        ("GET", "/", 404),
        ("GET", "/v1/connection/snapshots", 404),
        ("GET", "/v2/connection/snapshot", 404),
        ("GET", "/v1/connection/snapshot?extra=1", 404),
        ("POST", "/v1/connection/snapshot?", 404),
        ("POST", "/v1/connection/disconnect", 404),
        ("POST", SNAPSHOT, 405),
        ("PUT", SNAPSHOT, 405),
        ("PATCH", SNAPSHOT, 405),
        ("DELETE", SNAPSHOT, 405),
        ("HEAD", SNAPSHOT, 501),
        ("OPTIONS", SNAPSHOT, 501),
        ("OPTIONS", "/", 501),
    ] {
        let response = request(address, method, path);
        assert_eq!(status(&response), expected, "{method} {path}");
        let (headers, body) = response.split_once("\r\n\r\n").unwrap();
        let allow = headers.lines().find(|line| line.starts_with("allow:"));
        assert_eq!(
            allow,
            (expected == 405).then_some("allow: GET"),
            "{method} {path}"
        );
        assert!(body.is_empty(), "{method} {path}: unexpected error body");
    }
}

#[test]
fn client_disconnect_and_bridge_shutdown_leave_independent_process_running() {
    let (mut bridge, address) = start_bridge();
    let mut sentinel = Process(Command::new("sleep").arg("60").spawn().unwrap());
    assert_eq!(status(&request(address, "GET", SNAPSHOT)), 200);
    assert_eq!(status(&request(address, "GET", SNAPSHOT)), 200);
    assert!(sentinel.0.try_wait().unwrap().is_none());

    assert!(
        Command::new("kill")
            .args(["-INT", &bridge.0.id().to_string()])
            .status()
            .unwrap()
            .success()
    );
    let deadline = Instant::now() + TIMEOUT;
    loop {
        if let Some(status) = bridge.0.try_wait().unwrap() {
            assert!(status.success(), "bridge exited with {status}");
            break;
        }
        assert!(Instant::now() < deadline, "bridge did not shut down");
        thread::sleep(Duration::from_millis(10));
    }
    assert!(sentinel.0.try_wait().unwrap().is_none());
}

#[test]
fn pi_chat_http_checks_without_tmux() {
    // A valid request that reaches tmux must fail; no real tmux is in PATH.
    let (_bridge, address) = start_bridge_with(
        Command::new(BRIDGE)
            .env("PATH", "/dev/null")
            .arg("--enable-pane-input"),
    );
    let read = r#"{"sessionId":"$1","generation":"2-3","windowId":"@4","paneId":"%5"}"#;
    let edit = serde_json::json!({
        "sessionId": "$1", "generation": "2-3", "windowId": "@4", "paneId": "%5",
        "instanceId": "0123456789abcdef0123456789abcdef", "draftRevision": "9", "text": "π\n\t", "bridgeRevision": "stale",
    });
    let response = request(address, "GET", READ_CHAT);
    assert_chat_response(&response, 405);
    assert!(
        response
            .lines()
            .any(|line| line.eq_ignore_ascii_case("allow: POST"))
    );
    assert_chat_response(&request(address, "POST", EDIT_DRAFT), 415);
    assert_chat_response(
        &request_with_body(
            address,
            "POST",
            READ_CHAT,
            "Content-Type: application/json\r\n",
            "",
        ),
        400,
    );
    assert_chat_response(
        &post_chat(address, READ_CHAT, "Origin: http://local.test\r\n", read),
        403,
    );
    assert_chat_response(&post_chat(address, READ_CHAT, "", read), 503);
    assert_chat_response(
        &post_chat(address, READ_CHAT, "", r#"["$1","2-3","@4","%5"]"#),
        400,
    );
    assert_chat_response(
        &post_chat(
            address,
            READ_CHAT,
            "",
            &format!(r#"{},"instanceId":null}}"#, read.trim_end_matches('}')),
        ),
        400,
    );
    assert_chat_response(&post_chat(address, EDIT_DRAFT, "", &edit.to_string()), 409);
    let mut invalid = edit;
    for bad_text in ["\r".to_owned(), "\u{2028}".to_owned(), "😀".repeat(4097)] {
        invalid["text"] = bad_text.into();
        assert_chat_response(
            &post_chat(address, EDIT_DRAFT, "", &invalid.to_string()),
            400,
        );
    }
    invalid["text"] = "x".repeat(128 * 1024).into();
    assert_chat_response(
        &post_chat(address, EDIT_DRAFT, "", &invalid.to_string()),
        413,
    );

    let (_bridge, address) = start_bridge_with(Command::new(BRIDGE).env("PATH", "/dev/null"));
    assert_chat_response(&request(address, "POST", EDIT_DRAFT), 403);
}

#[test]
fn pi_history_requires_its_own_opt_in_and_validates_http_requests() {
    const LIST: &str = "/v1/workspace/list-pi-history";
    const NAVIGATE: &str = "/v1/workspace/navigate-pi-history";
    const HISTORY: &str = "--enable-pi-history";
    const INPUT: &str = "--enable-pane-input";
    for (flags, list, navigate) in [
        (&[][..], 403, 403),
        (&[INPUT, "--enable-pi-commands"][..], 403, 403),
        (&[HISTORY][..], 409, 403),
        (&[HISTORY, INPUT][..], 409, 409),
    ] {
        let (_bridge, address) =
            start_bridge_with(Command::new(BRIDGE).env("PATH", "/dev/null").args(flags));
        let id = "0123456789abcdef0123456789abcdef";
        let target = serde_json::json!({
            "sessionId": "$1", "generation": "2-3", "windowId": "@4", "paneId": "%5",
            "instanceId": id, "bridgeRevision": "stale"
        });
        let mut navigation = target.clone();
        navigation["revision"] = id.into();
        navigation["nodeId"] = "entry_0-A".into();
        navigation["summarize"] = false.into();
        navigation["operationId"] = id.into();
        for (path, body, expected) in [(LIST, &target, list), (NAVIGATE, &navigation, navigate)] {
            assert_chat_response(&post_chat(address, path, "", &body.to_string()), expected);
        }
        if navigate != 409 {
            continue;
        }
        for (path, body) in [(LIST, &target), (NAVIGATE, &navigation)] {
            let body = body.to_string();
            assert_chat_response(&post_chat(address, path, "Origin: null\r\n", &body), 403);
            let unknown = format!(r#"{},"extra":true}}"#, body.trim_end_matches('}'));
            assert_chat_response(&post_chat(address, path, "", &unknown), 400);
            let duplicate = format!(r#"{},"paneId":"%5"}}"#, body.trim_end_matches('}'));
            assert_chat_response(&post_chat(address, path, "", &duplicate), 400);
        }
        for (key, value) in [
            ("revision", id.to_uppercase().into()),
            ("nodeId", "a.b".into()),
            ("nodeId", "a".repeat(65).into()),
            ("operationId", "short".into()),
            ("summarize", "false".into()),
        ] {
            let mut invalid = navigation.clone();
            invalid[key] = value;
            assert_chat_response(&post_chat(address, NAVIGATE, "", &invalid.to_string()), 400);
        }
        assert_chat_response(&post_chat(address, LIST, "", &" ".repeat(257)), 413);
        assert_chat_response(
            &post_chat(address, NAVIGATE, "", &" ".repeat(128 * 1024 + 1)),
            413,
        );
    }
}

#[test]
fn pi_model_settings_require_pane_input_and_validate_requests() {
    const READ: &str = "/v1/workspace/read-pi-model-settings";
    const SET: &str = "/v1/workspace/set-pi-model-settings";
    let id = "0123456789abcdef0123456789abcdef";
    let target = serde_json::json!({
        "sessionId": "$1", "generation": "2-3", "windowId": "@4", "paneId": "%5",
        "instanceId": id, "bridgeRevision": "stale"
    });
    let mut set = target.clone();
    set["revision"] = id.into();
    set["change"] = serde_json::json!({"kind":"model", "provider":"p", "id":"π".repeat(128)});

    let (_off, disabled) = start_bridge();
    let (_on, enabled) = start_bridge_with(
        Command::new(BRIDGE)
            .env("PATH", "/dev/null")
            .arg("--enable-pane-input"),
    );
    let live_bridge_revision = revision(enabled);
    for (path, body, limit) in [(READ, &target, 256), (SET, &set, 128 * 1024)] {
        let mut current = body.clone();
        current["bridgeRevision"] = live_bridge_revision.clone().into();
        // A current bridge revision still requires the live target check (tmux is absent).
        assert_chat_response(&post_chat(enabled, path, "", &current.to_string()), 503);
        let body = body.to_string();
        assert_chat_response(&post_chat(disabled, path, "", &body), 403);
        assert_chat_response(&post_chat(enabled, path, "", &body), 409);
        assert_chat_response(&post_chat(enabled, path, "Origin: null\r\n", &body), 403);
        assert_chat_response(&post_chat(enabled, path, "", &" ".repeat(limit + 1)), 413);
        let extra = format!(r#"{},"extra":true}}"#, body.strip_suffix('}').unwrap());
        assert_chat_response(&post_chat(enabled, path, "", &extra), 400);
    }

    set["change"] = serde_json::json!({"kind":"effort", "effort":"π".repeat(128)});
    assert_chat_response(&post_chat(enabled, SET, "", &set.to_string()), 409);
    for change in [
        serde_json::json!({"kind":"effort", "effort":""}),
        serde_json::json!({"kind":"effort", "effort":"π".repeat(129)}),
        serde_json::json!({"kind":"effort", "effort":"low", "provider":"p"}),
        serde_json::json!({"kind":"model", "provider":"", "id":"m"}),
        serde_json::json!({"kind":"model", "provider":"p", "id":"π".repeat(129)}),
        serde_json::json!({"kind":"model", "provider":"p"}),
    ] {
        let mut invalid = set.clone();
        invalid["change"] = change;
        assert_chat_response(&post_chat(enabled, SET, "", &invalid.to_string()), 400);
    }
    set["revision"] = id.to_uppercase().into();
    assert_chat_response(&post_chat(enabled, SET, "", &set.to_string()), 400);
}

fn post_chat(address: SocketAddr, path: &str, extra_headers: &str, body: &str) -> String {
    request_with_body(
        address,
        "POST",
        path,
        &format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n{extra_headers}",
            body.len()
        ),
        body,
    )
}

fn assert_chat_response(response: &str, expected: u16) {
    assert_eq!(status(response), expected);
    let (headers, body) = response.split_once("\r\n\r\n").unwrap();
    assert!(
        headers
            .lines()
            .any(|line| line.eq_ignore_ascii_case("cache-control: no-store"))
    );
    assert!(body.is_empty());
}

#[test]
fn cli_rejects_invalid_ports() {
    for port in ["0", "65536"] {
        let output = Command::new(BRIDGE)
            .args(["--port", port])
            .output()
            .unwrap();
        assert!(!output.status.success());
        assert!(String::from_utf8_lossy(&output.stderr).contains("--port"));
    }
}
