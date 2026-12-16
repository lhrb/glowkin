//! Exercise HTTP against disposable tmux, with pane-local names standing in for herd.
use std::{
    collections::BTreeMap,
    ffi::OsStr,
    fs,
    io::{BufRead, BufReader, Read, Write},
    net::{SocketAddr, TcpListener, TcpStream},
    os::unix::{
        ffi::OsStrExt,
        fs::DirBuilderExt,
        fs::PermissionsExt,
        net::{UnixListener, UnixStream},
    },
    path::PathBuf,
    process::{Child, Command, Stdio},
    sync::mpsc,
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use serde_json::{Value, json};

const SNAPSHOT: &str = "/v1/connection/snapshot";
const START_AGENT: &str = "/v1/workspace/start-agent";
const ENABLE_START_AGENT: &str = "--enable-start-agent";
const LIST_PROJECT_FOLDERS: &str = "/v1/workspace/list-project-folders";
const OPEN_PROJECT: &str = "/v1/workspace/open-project";
const ENABLE_OPEN_PROJECT: &str = "--enable-open-project";
const OPEN_SHELL: &str = "/v1/workspace/open-shell";
const CLOSE_PANE: &str = "/v1/workspace/close-pane";
const ENABLE_CLOSE_PANE: &str = "--enable-close-pane";
const READ_PANE: &str = "/v1/workspace/read-pane";
const SEND_INPUT: &str = "/v1/workspace/send-input";
const READ_PI_CHAT: &str = "/v1/workspace/read-pi-chat";
const STREAM_PI_DRAFT: &str = "/v1/workspace/stream-pi-draft";
const EDIT_PI_DRAFT: &str = "/v1/workspace/edit-pi-draft";
const SEND_PI_DRAFT: &str = "/v1/workspace/send-pi-draft";
const ENABLE_PANE_INPUT: &str = "--enable-pane-input";
const ENABLE_TERMINAL_INPUT: &str = "--enable-terminal-input";
const TIMEOUT: Duration = Duration::from_secs(5);

const LIST_SAVED: &str = "/v1/workspace/list-saved-pi-sessions";
const RESUME_SAVED: &str = "/v1/workspace/resume-saved-pi-session";
const OUTCOME_SAVED: &str = "/v1/workspace/saved-pi-session-outcome";

fn start_saved_bridge(tmux: &Tmux, rows: &Value, options: &[&str]) -> Bridge {
    fs::write(tmux.dir.join("saved.json"), rows.to_string()).unwrap();
    let write_program = |name, script| {
        let path = tmux.dir.join(name);
        fs::write(&path, script).unwrap();
        fs::set_permissions(path, fs::Permissions::from_mode(0o700)).unwrap();
    };
    write_program("node", "#!/bin/sh\nexec /bin/cat saved.json\n");
    write_program(
        "pi",
        "#!/bin/sh\nprintf '%s\\0' \"$PWD\" \"$@\" >> \"${0%/*}/saved-launch\"\nexec /bin/sleep 300\n",
    );
    let path = std::env::join_paths(
        std::iter::once(tmux.dir.clone())
            .chain(std::env::split_paths(&std::env::var_os("PATH").unwrap())),
    )
    .unwrap();
    let mut command = tmux.command(env!("CARGO_BIN_EXE_glowkin-bridge"));
    command
        .args(options)
        .arg("--tmux-socket")
        .arg(&tmux.socket)
        .env("PATH", path)
        .env_remove("XDG_DATA_HOME");
    Bridge::start_command(command)
}

fn saved_row(id: &str, file: &std::path::Path, cwd: &std::path::Path) -> Value {
    json!({"id":id,"file":file,"cwd":cwd,"name":id,"preview":"hi","lastActivity":"2026-01-03T11:15:00.000Z"})
}

fn saved_json(bridge: &Bridge, route: &str, request: &Value) -> Value {
    let (status, headers, body) = bridge.post_json(route, request);
    assert_eq!(status, 200, "{route} {request} {body}");
    assert!(headers.contains("cache-control: no-store\r\n"));
    serde_json::from_str(&body).unwrap()
}

fn saved_identity(id: &str, file: &std::path::Path, cwd: &std::path::Path) -> Value {
    json!({"status":"ok","savedSessionId":id,"sessionFile":file,"cwd":cwd})
}

fn set_saved_marker(tmux: &Tmux, pane: &str, instance: &str) {
    tmux.run(&[
        "set-option",
        "-pt",
        pane,
        "@glowkin-chat",
        &format!("active:{instance}"),
    ]);
}

#[test]
fn saved_chat_agents_list_scope_and_guard_the_exact_launched_pane() {
    let tmux = Tmux::new();
    let anchor = tmux.start_named_pane("anchor", &["new-session", "-ds", "work", "/bin/sleep 300"]);
    let root = tmux.dir.join("root");
    let cwd = root.join("weird #{pane_id},' π");
    let missing = root.join("missing");
    fs::create_dir_all(&cwd).unwrap();
    fs::create_dir(&missing).unwrap();
    std::os::unix::fs::symlink(&tmux.dir, root.join("escape")).unwrap();
    let file = tmux.dir.join("saved #{pane_id},' π.jsonl");
    fs::write(&file, "{}").unwrap();
    let rows = json!([
        saved_row("eligible", &file, &cwd),
        saved_row("missing", &file, &missing),
        saved_row("outside", &file, &root.join("escape")),
    ]);
    let disabled = Bridge::start(&tmux);
    assert!(disabled.snapshot().get("resumeSavedChat").is_none());
    for route in [LIST_SAVED, RESUME_SAVED, OUTCOME_SAVED] {
        assert_eq!(disabled.post_json(route, &json!({})).0, 403);
    }
    let bridge = start_saved_bridge(
        &tmux,
        &rows,
        &[
            "--enable-saved-chat",
            "--saved-chat-root",
            root.to_str().unwrap(),
        ],
    );
    let snapshot = bridge.snapshot();
    assert_eq!(snapshot["resumeSavedChat"], true);
    assert_eq!(snapshot["paneInputEnabled"], false);
    assert_eq!(snapshot["startAgentEnabled"], false);
    let revision = &snapshot["revision"];
    let list = json!({"scope":"allProjects","bridgeRevision":revision});
    let rows = saved_json(&bridge, LIST_SAVED, &list);
    assert!(rows.get("folder").is_none());
    assert_eq!(rows["sessions"].as_array().unwrap().len(), 2);
    let entry = &rows["sessions"][0];
    assert_eq!(entry["cwd"], json!(cwd));
    assert_eq!(entry["liveStatus"], "unknown");
    assert!(entry.get("file").is_none());
    let missing_key = rows["sessions"][1]["key"].clone();
    fs::remove_dir(&missing).unwrap();
    let op_id = "a".repeat(32);
    let outcome = json!({"operationId":op_id,"bridgeRevision":revision});
    assert_eq!(bridge.post_json(OUTCOME_SAVED, &outcome).0, 404);
    let mut resume = list.clone();
    resume["operationId"] = json!(op_id);
    resume["key"] = missing_key;
    assert_eq!(bridge.post_json(RESUME_SAVED, &resume).0, 410);
    resume["key"] = json!("0".repeat(64));
    assert_eq!(bridge.post_json(RESUME_SAVED, &resume).0, 404);
    resume["key"] = entry["key"].clone();
    let mut stale = resume.clone();
    stale["bridgeRevision"] = disabled.snapshot()["revision"].clone();
    assert_eq!(bridge.post_json(RESUME_SAVED, &stale).0, 409);

    // Unknown active registrations cannot be taken as evidence no chat is open.
    let unknown = uuid::Uuid::new_v4().simple().to_string();
    set_saved_marker(&tmux, &anchor, &unknown);
    let mut other = resume.clone();
    other["operationId"] = json!("e".repeat(32));
    assert_eq!(bridge.post_json(RESUME_SAVED, &other).0, 503);
    assert_eq!(tmux.windows().len(), 1);
    tmux.run(&["set-option", "-pu", "-t", &anchor, "@glowkin-chat"]);

    assert_eq!(
        saved_json(&bridge, RESUME_SAVED, &resume)["state"],
        "pending"
    );
    assert_eq!(
        saved_json(&bridge, RESUME_SAVED, &resume)["state"],
        "pending"
    );
    other["operationId"] = json!("b".repeat(32));
    assert_eq!(bridge.post_json(RESUME_SAVED, &other).0, 409);
    let launched = tmux.run(&["list-panes", "-s", "-F", "#{pane_id}"]);
    let launched = launched.lines().find(|pane| *pane != anchor).unwrap();
    let mut expected = cwd.as_os_str().as_bytes().to_vec();
    expected.extend_from_slice(b"\0--session\0");
    expected.extend_from_slice(file.as_os_str().as_bytes());
    expected.push(0);
    tmux.assert_reader_bytes("saved-launch", &expected);

    let instance = uuid::Uuid::new_v4().simple().to_string();
    let socket = PiSocket::bind(&instance);
    set_saved_marker(&tmux, launched, &instance);
    let poll = |reply: Value| {
        thread::scope(|scope| {
            let request = scope.spawn(|| socket.reply_once(Some(reply)));
            let result = saved_json(&bridge, OUTCOME_SAVED, &outcome);
            let request = request.join().unwrap();
            assert_eq!(request["op"], "savedSessionIdentity");
            assert_eq!(request["paneId"], launched);
            result
        })
    };
    assert_eq!(
        poll(saved_identity("wrong", &file, &cwd))["state"],
        "pending"
    );
    let wrong_file = tmux.dir.join("wrong.jsonl");
    fs::write(&wrong_file, "{}").unwrap();
    assert_eq!(
        poll(saved_identity("eligible", &wrong_file, &cwd))["state"],
        "pending"
    );
    assert_eq!(
        poll(saved_identity("eligible", &file, &root))["state"],
        "pending"
    );
    let verified = poll(saved_identity("eligible", &file, &cwd));
    assert_eq!(verified["state"], "verified");
    assert_eq!(verified["target"]["paneId"], launched);
    assert_eq!(verified["target"]["instanceId"], instance);
    assert_eq!(verified["target"]["bridgeRevision"], *revision);
    assert_eq!(poll(saved_identity("eligible", &file, &cwd)), verified);
    tmux.run(&[
        "set-option",
        "-pt",
        launched,
        "@glowkin-chat",
        &format!("exited:{instance}"),
    ]);
    assert_eq!(bridge.post_json(OUTCOME_SAVED, &outcome).0, 410);
    assert_eq!(tmux.windows().len(), 2);
}

#[test]
fn saved_chat_folder_resume_reconciles_uncertain_delivery_without_redispatch() {
    let tmux = Tmux::new();
    let pane = tmux.start_named_pane("source", &["new-session", "-ds", "work", "/bin/sleep 300"]);
    let cwd = tmux.dir.join("folder");
    fs::create_dir(&cwd).unwrap();
    let file = tmux.dir.join("saved.jsonl");
    fs::write(&file, "{}").unwrap();
    let rows = json!([
        saved_row("saved-1", &file, &cwd),
        saved_row("other-folder", &file, &tmux.dir)
    ]);
    let enabled = start_saved_bridge(
        &tmux,
        &rows,
        &["--enable-saved-chat", "--enable-pane-input"],
    );
    let snapshot = enabled.snapshot();
    let old_instance = uuid::Uuid::new_v4().simple().to_string();
    let old_socket = PiSocket::bind(&old_instance);
    set_saved_marker(&tmux, &pane, &old_instance);
    let mut source = pane_target(&snapshot["workspace"], "source");
    source["bridgeRevision"] = snapshot["revision"].clone();
    source["instanceId"] = json!(old_instance);
    let mut list =
        json!({"scope":"thisFolder","bridgeRevision":snapshot["revision"],"source":source});
    let mut invalid = list.clone();
    invalid.as_object_mut().unwrap().remove("source");
    assert_eq!(enabled.post_json(LIST_SAVED, &invalid).0, 400);
    invalid = list.clone();
    invalid["source"]["instanceId"] = json!("a".repeat(32));
    assert_eq!(enabled.post_json(LIST_SAVED, &invalid).0, 409);
    let old_identity = json!({"status":"ok","savedSessionId":"old","cwd":cwd});
    let scoped = thread::scope(|scope| {
        let worker = scope.spawn(|| {
            for _ in 0..2 {
                assert_eq!(
                    old_socket.reply_once(Some(old_identity.clone()))["op"],
                    "savedSessionIdentity"
                );
            }
        });
        let result = saved_json(&enabled, LIST_SAVED, &list);
        worker.join().unwrap();
        result
    });
    assert_eq!(scoped["folder"], json!(cwd));
    assert_eq!(scoped["sessions"].as_array().unwrap().len(), 1);
    let key = scoped["sessions"][0]["key"].clone();
    let op_id = "c".repeat(32);
    let outcome = json!({"operationId":op_id,"bridgeRevision":snapshot["revision"]});
    list["key"] = key;
    list["operationId"] = json!(op_id);
    let all = json!({"scope":"allProjects","bridgeRevision":snapshot["revision"],"key":list["key"],"operationId":op_id});
    assert_eq!(enabled.post_json(RESUME_SAVED, &all).0, 404);

    thread::scope(|scope| {
        let worker = scope.spawn(|| {
            for _ in 0..3 {
                assert_eq!(
                    old_socket.reply_once(Some(old_identity.clone()))["op"],
                    "savedSessionIdentity"
                );
            }
            // Dispatch arrived, acceptance reply was lost. The old instance's
            // identity alone cannot verify success, even with the desired file.
            let mutation = old_socket.reply_once(None);
            assert_eq!(mutation["op"], "resumeSavedSession");
            assert_eq!(mutation["savedSessionId"], "saved-1");
            assert_eq!(mutation["sessionFile"], json!(file));
            let request = old_socket.reply_once(Some(saved_identity("saved-1", &file, &cwd)));
            assert_eq!(request["op"], "savedSessionIdentity");
        });
        assert_eq!(
            saved_json(&enabled, RESUME_SAVED, &list)["state"],
            "uncertain"
        );
        worker.join().unwrap();
    });
    let mut duplicate = list.clone();
    duplicate["operationId"] = json!("d".repeat(32));
    thread::scope(|scope| {
        let worker = scope.spawn(|| old_socket.reply_once(Some(old_identity.clone())));
        assert_eq!(enabled.post_json(RESUME_SAVED, &duplicate).0, 409);
        assert_eq!(worker.join().unwrap()["op"], "savedSessionIdentity");
    });
    assert_eq!(
        old_socket.listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );

    let new_instance = uuid::Uuid::new_v4().simple().to_string();
    let new_socket = PiSocket::bind(&new_instance);
    set_saved_marker(&tmux, &pane, &new_instance);
    let verified = thread::scope(|scope| {
        let worker =
            scope.spawn(|| new_socket.reply_once(Some(saved_identity("saved-1", &file, &cwd))));
        let result = saved_json(&enabled, OUTCOME_SAVED, &outcome);
        assert_eq!(worker.join().unwrap()["instanceId"], new_instance);
        result
    });
    assert_eq!(verified["state"], "verified");
    assert_eq!(verified["target"]["paneId"], pane);
    assert_eq!(verified["target"]["instanceId"], new_instance);
    assert_eq!(tmux.windows().len(), 1);
}

#[test]
fn close_pane_rechecks_layout_and_preserves_a_session() {
    let tmux = Tmux::new();
    let sibling = tmux.start_named_pane(
        "sibling",
        &["new-session", "-ds", "work", "-n", "main", "/bin/sleep 300"],
    );
    let split = tmux.start_named_pane(
        "split",
        &["split-window", "-dt", &sibling, "/bin/sleep 300"],
    );
    tmux.new_window_at("other", &tmux.dir);
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_CLOSE_PANE]);
    let snapshot = bridge.snapshot();
    assert_eq!(snapshot["closePaneEnabled"], true);
    assert!(snapshot.get("closeWindowEnabled").is_none());
    let target_for = |name| close_target(&snapshot, name);
    let mut target = target_for("split");
    let disabled = Bridge::start(&tmux);
    assert!(disabled.snapshot().get("closePaneEnabled").is_none());
    assert_eq!(disabled.post_json(CLOSE_PANE, &target).0, 403);
    assert_eq!(
        bridge.post_json("/v1/workspace/close-window", &target).0,
        404
    );

    let before = tmux.panes();
    target["closesWindow"] = json!(true);
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 409);
    target["closesWindow"] = json!(false);
    let mut stale = target.clone();
    stale["windowId"] = target_for("other")["windowId"].clone();
    assert_eq!(bridge.post_json(CLOSE_PANE, &stale).0, 409);
    stale = target.clone();
    stale["bridgeRevision"] = disabled.snapshot()["revision"].clone();
    assert_eq!(bridge.post_json(CLOSE_PANE, &stale).0, 409);
    assert_eq!(tmux.panes(), before);

    let (status, headers, body) = bridge.post_json(CLOSE_PANE, &target);
    assert_eq!((status, body.as_str()), (204, ""));
    assert!(headers.contains("cache-control: no-store\r\n"));
    assert_eq!(tmux.windows().len(), 2);
    let after = tmux.panes();
    assert!(after.contains(&format!(":{sibling} pid=")));
    assert!(!after.contains(&format!(":{split} pid=")));
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 409);

    // The sibling was a split at list time, but is now its window's last pane.
    let mut target = target_for("sibling");
    assert_eq!(target["closesWindow"], false);
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 409);
    assert_eq!(tmux.panes(), after);
    target["closesWindow"] = json!(true);
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 204);
    assert_eq!(tmux.windows().len(), 1);

    let other = target_for("other");
    let other_pane = other["paneId"].as_str().unwrap();
    // Adding and then removing a sibling makes a previously safe shape final.
    let extra = tmux.start_named_pane(
        "extra",
        &["split-window", "-dt", other_pane, "/bin/sleep 300"],
    );
    let mut target = close_target(&bridge.snapshot(), "other");
    assert_eq!(target["closesWindow"], false);
    tmux.run(&["kill-pane", "-t", &extra]);
    let before = tmux.panes();
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 422);
    target["closesWindow"] = json!(true);
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 422);
    assert_eq!(tmux.panes(), before);

    let window = target["windowId"].as_str().unwrap();
    tmux.run(&["link-window", "-s", window, "-t", "work:7"]);
    let before = tmux.panes();
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 422);
    assert_eq!(tmux.panes(), before);
}

#[test]
fn close_pane_refuses_hooks_that_could_close_the_session() {
    let tmux = Tmux::new();
    let sibling =
        tmux.start_named_pane("sibling", &["new-session", "-ds", "work", "/bin/sleep 300"]);
    tmux.start_named_pane(
        "split",
        &["split-window", "-dt", &sibling, "/bin/sleep 300"],
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_CLOSE_PANE]);
    let target = close_target(&bridge.snapshot(), "split");
    let before = tmux.panes();
    for (scope, hook) in [
        ("-g", "after-kill-pane[77]"),
        ("-w", "window-layout-changed[83]"),
    ] {
        let pane = target["paneId"].as_str().unwrap();
        tmux.run(&["set-hook", scope, "-t", pane, hook, "kill-session -t work"]);
        assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 409, "{hook}");
        assert_eq!(tmux.panes(), before);
        tmux.run(&["set-hook", "-u", scope, "-t", pane, hook]);
    }
    assert_eq!(bridge.post_json(CLOSE_PANE, &target).0, 204);
    assert_eq!(panes(&bridge.workspace()).len(), 1);
}

#[test]
fn close_pane_advertises_only_verified_pi_instances_and_rechecks_mode() {
    let tmux = Tmux::new();
    let sibling =
        tmux.start_named_pane("sibling", &["new-session", "-ds", "work", "/bin/sleep 300"]);
    let pane = tmux.start_named_pane("pi", &["split-window", "-dt", &sibling, "/bin/sleep 300"]);
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_CLOSE_PANE]);
    let disabled = Bridge::start(&tmux);
    let terminal = close_target(&bridge.snapshot(), "pi");
    let instance = uuid::Uuid::new_v4().simple().to_string();
    let marker = |scope, target, value| {
        tmux.run(&["set-option", scope, "-t", target, "@glowkin-chat", value]);
    };
    let window = terminal["windowId"].as_str().unwrap();
    let active = format!("active:{instance}");
    marker("-w", window, &active);
    let pending = bridge.snapshot();
    let row = pane_named(&pending["workspace"], "pi");
    assert!(row.get("mode").is_none());
    assert!(row.get("piInstanceId").is_none());
    let before = tmux.panes();
    assert_eq!(bridge.post_json(CLOSE_PANE, &terminal).0, 409);
    let mut forged = terminal.clone();
    forged["mode"] = json!("pi");
    forged["instanceId"] = json!(instance);
    assert_eq!(bridge.post_json(CLOSE_PANE, &forged).0, 409);

    marker("-p", &pane, &active);
    let pending = bridge.snapshot();
    let row = pane_named(&pending["workspace"], "pi");
    assert!(row.get("mode").is_none());
    assert!(row.get("piInstanceId").is_none());
    let socket = PiSocket::bind(&instance);
    let verified = |bridge: &Bridge| {
        thread::scope(|scope| {
            let pi = scope.spawn(|| {
                socket.reply_once(Some(json!({
                    "status":"ok", "instanceId":instance, "draftRevision":"d".repeat(32),
                    "draft":null, "activity":"idle", "queued":false, "subagents":null, "messages":[]
                })))
            });
            let snapshot = bridge.snapshot();
            let request = pi.join().unwrap();
            assert_eq!(request["op"], "read");
            assert_eq!(request["paneId"], pane);
            snapshot
        })
    };
    let snapshot = verified(&disabled);
    let row = pane_named(&snapshot["workspace"], "pi");
    assert_eq!(row["mode"], "pi");
    assert!(row.get("piInstanceId").is_none());
    let snapshot = verified(&bridge);
    let row = pane_named(&snapshot["workspace"], "pi");
    assert_eq!(row["mode"], "pi");
    assert_eq!(row["piInstanceId"], instance);
    let pi = close_target(&snapshot, "pi");
    let replacement = format!("active:{}", uuid::Uuid::new_v4().simple());
    marker("-p", &pane, &replacement);
    assert_eq!(bridge.post_json(CLOSE_PANE, &pi).0, 409);
    assert_eq!(bridge.post_json(CLOSE_PANE, &terminal).0, 409);
    marker("-p", &pane, "unknown:marker");
    assert_eq!(bridge.post_json(CLOSE_PANE, &terminal).0, 409);
    assert_eq!(tmux.panes(), before);
    marker("-p", &pane, &active);
    assert_eq!(bridge.post_json(CLOSE_PANE, &pi).0, 204);
    assert_eq!(panes(&bridge.workspace()).len(), 1);
}

fn close_target(snapshot: &Value, name: &str) -> Value {
    let workspace = &snapshot["workspace"];
    let row = pane_named(workspace, name);
    let mut target = target_for_pane(workspace, row);
    target["bridgeRevision"] = snapshot["revision"].clone();
    target["mode"] = row["mode"].clone();
    target["closesWindow"] = json!(
        panes(workspace)
            .iter()
            .filter(|p| p["windowId"] == row["windowId"])
            .count()
            == 1
    );
    if let Some(instance) = row.get("piInstanceId") {
        target["instanceId"] = instance.clone();
    }
    target
}

#[test]
fn start_agent_is_opt_in_and_launches_plain_pi_detached_in_the_exact_anchor_folder() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    let project = tmux.dir.join("qu,#}#{uid}#(pwd)\tline\n'\"\\$()/project π");
    fs::create_dir_all(&project).unwrap();
    tmux.new_window_at("anchor", &project);

    let bin = tmux.dir.join("bin");
    fs::create_dir(&bin).unwrap();
    let real_tmux = std::env::split_paths(&std::env::var_os("PATH").unwrap())
        .filter(|dir| dir.is_absolute())
        .map(|dir| dir.join("tmux"))
        .find(|path| path.is_file())
        .unwrap();
    std::os::unix::fs::symlink(&real_tmux, bin.join("tmux")).unwrap();
    let mut command = tmux.command(env!("CARGO_BIN_EXE_glowkin-bridge"));
    command
        .args([ENABLE_START_AGENT, "--tmux-socket"])
        .arg(&tmux.socket)
        .env("PATH", &bin);
    let bridge = Bridge::start_command(command);
    let workspace = bridge.workspace();
    let target = pane_target(&workspace, "anchor");
    assert_eq!(
        pane_named(&workspace, "anchor")["folder"]["name"],
        "project π"
    );
    let before = tmux.panes();
    assert_eq!(bridge.post_json(START_AGENT, &target).0, 409); // No Pi on PATH.
    assert_eq!(tmux.panes(), before);
    install_fake_pi(&bin);

    let disabled = Bridge::start_with_input(&tmux);
    assert_eq!(disabled.post_json(START_AGENT, &target).0, 403);
    let mut malformed = target.clone();
    malformed["path"] = json!("/tmp");
    assert_eq!(bridge.post_json(START_AGENT, &malformed).0, 400);
    malformed = target.clone();
    malformed["paneId"] = json!("%01");
    assert_eq!(bridge.post_json(START_AGENT, &malformed).0, 400);
    assert_eq!(
        bridge
            .post_json(START_AGENT, &json!(["$0", "1-2", "@1", "%1"]))
            .0,
        400
    );
    let mut stale = target.clone();
    stale["generation"] = json!("1-2");
    assert_eq!(bridge.post_json(START_AGENT, &stale).0, 409);
    stale = target.clone();
    stale["paneId"] = pane_target(&workspace, "focus")["paneId"].clone();
    assert_eq!(bridge.post_json(START_AGENT, &stale).0, 409);
    assert_eq!(tmux.panes(), before);
    assert!(!tmux.dir.join("launched").exists());

    tmux.run(&[
        "split-window",
        "-t",
        "work:anchor",
        "-c",
        "/",
        "/bin/sleep 300",
    ]);

    let (status, _, body) = bridge.post_json(START_AGENT, &target);
    assert_eq!((status, body.as_str()), (204, ""));
    assert_eq!(tmux.windows().len(), 3);
    assert_eq!(
        tmux.run(&["display-message", "-p", "-t", "work:", "#{window_name}"]),
        "focus"
    );
    let mut expected = project.as_os_str().as_bytes().to_vec();
    expected.extend_from_slice(&[0, b'0', 0]);
    tmux.assert_reader_bytes("launched", &expected);
}

#[test]
fn start_agent_rechecks_cwd_at_submission_and_never_retries_an_unknown_outcome() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    let project = tmux.dir.join("before");
    fs::create_dir(&project).unwrap();
    tmux.new_window_at("anchor", &project);
    install_fake_pi(&tmux.dir);
    let bridge = Bridge::start_with_tmux_wrapper(
        &tmux,
        &[ENABLE_START_AGENT],
        r#"#!/bin/sh
PATH=${PATH#*:}; export PATH
case "$*" in
    *"source-file -")
        if [ -d before ]; then
            mv before after || exit 1
        else
            echo attempt >> submissions
            tmux -S "$GLOWKIN_TEST_SOCKET" "$@" >/dev/null || exit $?
            exec /bin/sleep 15
        fi
        ;;
esac
exec tmux -S "$GLOWKIN_TEST_SOCKET" "$@"
"#,
    );
    let target = pane_target(&bridge.workspace(), "anchor");
    let before = tmux.panes();
    assert_eq!(bridge.post_json(START_AGENT, &target).0, 409);
    assert!(tmux.dir.join("after").is_dir());
    assert_eq!(tmux.panes(), before);
    assert!(!tmux.dir.join("launched").exists());
    assert_eq!(bridge.post_json(START_AGENT, &target).0, 503);
    assert_eq!(tmux.windows().len(), 3);
    let mut expected = tmux.dir.join("after").as_os_str().as_bytes().to_vec();
    expected.extend_from_slice(&[0, b'0', 0]);
    tmux.assert_reader_bytes("launched", &expected);
    fs::remove_dir(tmux.dir.join("after")).unwrap();
    let panes = tmux.panes();
    assert_eq!(bridge.post_json(START_AGENT, &target).0, 409);
    assert_eq!(tmux.panes(), panes);
    assert_eq!(
        fs::read_to_string(tmux.dir.join("submissions")).unwrap(),
        "attempt\n"
    );
}

fn install_fake_pi(bin: &std::path::Path) {
    let pi = bin.join("pi");
    fs::write(&pi, "#!/bin/sh\nprintf '%s\\0%s\\0' \"$PWD\" \"$#\" > \"$HOME/../launched\"\nexec /bin/sleep 300\n").unwrap();
    fs::set_permissions(pi, fs::Permissions::from_mode(0o700)).unwrap();
}

#[test]
fn open_project_is_independent_and_launches_pi_in_the_selected_folder_without_an_anchor() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "-c",
        tmux.dir.to_str().unwrap(),
        "/bin/sleep 300",
    ]);
    // The only pane is unnamed and outside the project tree.
    let root = tmux.dir.join("home/workspace");
    let name = "project π '\"\\$() #{uid} #(pwd) ,}";
    let project = root.join("parent").join(name);
    fs::create_dir_all(&project).unwrap();
    let outside = tmux.dir.join("home/outside");
    fs::create_dir_all(outside.join("child")).unwrap();
    std::os::unix::fs::symlink(&outside, root.join("link")).unwrap();
    fs::write(root.join("file"), "not a folder").unwrap();
    install_fake_pi(&tmux.dir);

    let path = std::env::join_paths(
        std::iter::once(tmux.dir.clone())
            .chain(std::env::split_paths(&std::env::var_os("PATH").unwrap())),
    )
    .unwrap();
    let mut command = tmux.command(env!("CARGO_BIN_EXE_glowkin-bridge"));
    command
        .args([ENABLE_OPEN_PROJECT, "--tmux-socket"])
        .arg(&tmux.socket)
        .env("PATH", path);
    let bridge = Bridge::start_command(command);
    let (status, body) = bridge.request("GET", SNAPSHOT, "", "");
    assert_eq!(status, 200, "{body}");
    let snapshot: Value = serde_json::from_str(&body).unwrap();
    assert_eq!(snapshot["openProjectEnabled"], true);
    assert_eq!(snapshot["startAgentEnabled"], false);
    let mut target = open_target(&snapshot["workspace"]);

    let root_request = json!({"folderId": ""});
    let list_child = |request: &Value, name: &str| {
        let (status, _, body) = bridge.post_json(LIST_PROJECT_FOLDERS, request);
        assert_eq!(status, 200, "{request}: {body}");
        let response: Value = serde_json::from_str(&body).unwrap();
        let [folder] = response["folders"].as_array().unwrap().as_slice() else {
            panic!("expected only {name:?}: {response}");
        };
        assert_eq!(folder["name"], name);
        let id = folder["id"].as_str().expect("folder ID");
        assert!(!id.is_empty(), "child must not reuse the root ID");
        json!(id)
    };
    let parent = list_child(&root_request, "parent");
    target["folderId"] = list_child(&json!({"folderId": parent}), name);

    let before = tmux.windows();
    for args in [&[][..], &[ENABLE_START_AGENT][..]] {
        let disabled = Bridge::start_with_input_args(&tmux, args);
        let (status, body) = disabled.request("GET", SNAPSHOT, "", "");
        assert_eq!(status, 200, "{body}");
        let snapshot: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(snapshot["openProjectEnabled"], false, "{args:?}");
        assert_eq!(
            disabled.post_json(LIST_PROJECT_FOLDERS, &root_request).0,
            403
        );
        assert_eq!(disabled.post_json(OPEN_PROJECT, &target).0, 403);
    }

    for (route, request) in [
        (LIST_PROJECT_FOLDERS, &root_request),
        (OPEN_PROJECT, &target),
    ] {
        let mut extra = request.clone();
        extra["path"] = json!("unrecognized");
        assert_eq!(bridge.post_json(route, &extra).0, 400, "{route}");
        let body = request.to_string();
        let headers = format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\nOrigin: null\r\n",
            body.len()
        );
        assert_eq!(
            bridge.request("POST", route, &headers, &body).0,
            403,
            "{route} accepted a browser-origin request"
        );
        let headers = format!(
            "Content-Type: text/plain\r\nContent-Length: {}\r\n",
            body.len()
        );
        assert_eq!(
            bridge.request("POST", route, &headers, &body).0,
            415,
            "{route}"
        );
    }

    let mut rejected = target.clone();
    rejected["generation"] = json!("1-2");
    assert_eq!(bridge.post_json(OPEN_PROJECT, &rejected).0, 409);
    rejected = target.clone();
    rejected["folderId"] = json!("missing");
    assert_eq!(bridge.post_json(OPEN_PROJECT, &rejected).0, 409);
    for id in [
        "../outside",
        outside.to_str().unwrap(),
        "link",
        "link/child",
        "file",
    ] {
        let folder = json!({"folderId": id});
        rejected["folderId"] = json!(id);
        for (route, request) in [(LIST_PROJECT_FOLDERS, &folder), (OPEN_PROJECT, &rejected)] {
            let (status, _, body) = bridge.post_json(route, request);
            assert!(
                (400..500).contains(&status),
                "{route} {id:?}: {status} {body}"
            );
        }
    }
    assert_eq!(
        tmux.windows(),
        before,
        "a rejected request created a window"
    );
    tmux.run(&["new-session", "-d", "-s", "other", "/bin/sleep 300"]);
    let multiple = tmux.windows();
    assert_eq!(bridge.post_json(OPEN_PROJECT, &target).0, 409);
    assert_eq!(tmux.windows(), multiple, "launch with multiple sessions");
    tmux.run(&["kill-session", "-t", "other"]);
    assert!(!tmux.dir.join("launched").exists());

    let (status, _, body) = bridge.post_json(OPEN_PROJECT, &target);
    assert_eq!((status, body.as_str()), (204, ""));
    assert_eq!(tmux.windows().len(), before.len() + 1);
    assert_eq!(
        tmux.run(&["display-message", "-p", "-t", "work:", "#{window_name}"]),
        "focus"
    );
    let mut expected = project.as_os_str().as_bytes().to_vec();
    expected.extend_from_slice(&[0, b'0', 0]);
    tmux.assert_reader_bytes("launched", &expected);
}

#[test]
fn open_project_reports_uncertainty_when_tmux_accepts_but_the_reply_is_lost() {
    let tmux = Tmux::new();
    tmux.run(&["new-session", "-d", "-s", "work", "/bin/sleep 300"]);
    let root = tmux.dir.join("home/workspace");
    fs::create_dir(&root).unwrap();
    install_fake_pi(&tmux.dir);
    let bridge = Bridge::start_with_tmux_wrapper(
        &tmux,
        &[ENABLE_OPEN_PROJECT],
        r#"#!/bin/sh
PATH=${PATH#*:}; export PATH
case "$*" in
    *"source-file -"|*"new-window "*)
        echo attempt >> submissions
        tmux -S "$GLOWKIN_TEST_SOCKET" "$@" >/dev/null || exit $?
        exec /bin/sleep 15
        ;;
esac
exec tmux -S "$GLOWKIN_TEST_SOCKET" "$@"
"#,
    );
    let mut target = open_target(&bridge.workspace());
    target["folderId"] = json!("");
    assert_eq!(bridge.post_json(OPEN_PROJECT, &target).0, 503);
    assert_eq!(tmux.windows().len(), 2);
    assert_eq!(
        fs::read_to_string(tmux.dir.join("submissions")).unwrap(),
        "attempt\n"
    );
    let mut expected = root.as_os_str().as_bytes().to_vec();
    expected.extend_from_slice(&[0, b'0', 0]);
    tmux.assert_reader_bytes("launched", &expected);
}

#[test]
fn snapshot_advertises_the_input_flag_as_a_boolean() {
    let tmux = Tmux::new();
    for enabled in [false, true] {
        let bridge = if enabled {
            Bridge::start_with_input(&tmux)
        } else {
            Bridge::start(&tmux)
        };
        let (status, body) = bridge.request("GET", SNAPSHOT, "", "");
        assert_eq!(status, 200);
        let snapshot: Value = serde_json::from_str(&body).unwrap();
        assert_eq!(snapshot["paneInputEnabled"], enabled);
    }
}

#[test]
fn send_pi_draft_requires_input_and_exact_target_and_distinguishes_socket_outcomes() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "pi",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:pi", "pi");
    let bridge = Bridge::start_with_input(&tmux);
    let snapshot: Value = serde_json::from_str(&bridge.request("GET", SNAPSHOT, "", "").1).unwrap();
    let mut target = pane_target(&snapshot["workspace"], "pi");
    let instance_id = uuid::Uuid::new_v4().simple().to_string();
    target["instanceId"] = json!(instance_id);
    let mut body = target.clone();
    body["bridgeRevision"] = snapshot["revision"].clone();
    body["draftRevision"] = json!("c".repeat(32));
    body["text"] = json!("/skill:literal\nπ\t ");

    let disabled = Bridge::start(&tmux);
    assert_eq!(disabled.post_json(SEND_PI_DRAFT, &body).0, 403);
    let mut invalid = body.clone();
    invalid["text"] = json!("\n\t\u{feff} ");
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &invalid).0, 400);
    invalid = body.clone();
    invalid["bridgeRevision"] = json!("replaced bridge");
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &invalid).0, 409);
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &body).0, 409); // No exact instance.

    let pane_id = target["paneId"].as_str().unwrap();
    tmux.run(&[
        "set-option",
        "-p",
        "-t",
        pane_id,
        "@glowkin-chat",
        &format!("active:{instance_id}"),
    ]);
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &body).0, 503); // No socket.
    invalid = body.clone();
    invalid["instanceId"] = json!("b".repeat(32));
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &invalid).0, 409);
    invalid = body.clone();
    invalid["paneId"] = json!("%99");
    assert_eq!(bridge.post_json(SEND_PI_DRAFT, &invalid).0, 409);

    let socket = PiSocket::bind(&instance_id);
    for (reply, expected) in [
        (Some(json!({"status":"unavailable"})), 404), // Legacy unknown operation.
        (Some(json!({"status":"conflict"})), 409),
        (Some(json!({"status":"blocked"})), 409),
        (None, 503), // Outcome lost after reading the request, never retry.
        (Some(json!({"status":"ok"})), 204),
    ] {
        let (status, seen) = thread::scope(|scope| {
            let pi = scope.spawn(|| socket.reply_once(reply));
            let (status, headers, response) = bridge.post_json(SEND_PI_DRAFT, &body);
            assert_eq!(response, "");
            assert!(headers.contains("cache-control: no-store\r\n"));
            (status, pi.join().unwrap())
        });
        assert_eq!(status, expected);
        let mut expected = body.clone();
        expected.as_object_mut().unwrap().remove("bridgeRevision");
        expected["op"] = json!("send");
        assert_eq!(seen, expected);
        assert_eq!(
            socket.listener.accept().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock
        );
    }

    let mut snapshot = json!({
        "status":"ok", "instanceId":instance_id, "draftRevision":"c".repeat(32),
        "draft":null, "activity":"idle", "queued":false, "subagents":null,
        "messages":[{"id":"e0", "role":"user", "text":"summary"}]
    });
    for supported in [false, true] {
        if supported {
            snapshot["sendEpoch"] = json!("d".repeat(32));
            snapshot["messages"][0]["textComplete"] = json!(false);
        }
        thread::scope(|scope| {
            let pi = scope.spawn(|| socket.reply_once(Some(snapshot.clone())));
            let (status, _, response) = bridge.post_json(READ_PI_CHAT, &target);
            assert_eq!(status, 200);
            let mut expected = snapshot.clone();
            expected.as_object_mut().unwrap().remove("status");
            expected["inputEnabled"] = json!(true);
            assert_eq!(serde_json::from_str::<Value>(&response).unwrap(), expected);
            let mut expected = target.clone();
            expected["op"] = json!("read");
            expected["includeSend"] = json!(true);
            assert_eq!(pi.join().unwrap(), expected);
        });
    }
}

#[test]
fn pi_history_forwards_exact_target_and_validates_socket_replies() {
    const LIST: &str = "/v1/workspace/list-pi-history";
    const NAVIGATE: &str = "/v1/workspace/navigate-pi-history";
    const HISTORY: &str = "--enable-pi-history";
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "pi",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:pi", "pi");
    let reader = Bridge::start_with_input_args(&tmux, &[HISTORY]);
    let writer = Bridge::start_with_input_args(&tmux, &[HISTORY, ENABLE_PANE_INPUT]);
    let instance = uuid::Uuid::new_v4().simple().to_string();
    let revision = "a".repeat(32);
    let operation = "b".repeat(32);
    let snapshot = |bridge: &Bridge| -> Value {
        serde_json::from_str(&bridge.request("GET", SNAPSHOT, "", "").1).unwrap()
    };
    let read_snapshot = snapshot(&reader);
    let mut target = pane_target(&read_snapshot["workspace"], "pi");
    target["instanceId"] = json!(instance);
    let mut list = target.clone();
    list["bridgeRevision"] = read_snapshot["revision"].clone();
    let mut navigate = target.clone();
    navigate["bridgeRevision"] = snapshot(&writer)["revision"].clone();
    navigate["revision"] = json!(revision);
    navigate["nodeId"] = json!("root_1");
    navigate["summarize"] = json!(true);
    navigate["operationId"] = json!(operation);

    let pane = target["paneId"].as_str().unwrap();
    let marker = |state| {
        tmux.run(&[
            "set-option",
            "-p",
            "-t",
            pane,
            "@glowkin-chat",
            &format!("{state}:{instance}"),
        ]);
    };
    assert_eq!(reader.post_json(LIST, &list).0, 409);
    marker("exited");
    assert_eq!(reader.post_json(LIST, &list).0, 410);
    marker("active");
    assert_eq!(writer.post_json(NAVIGATE, &navigate).0, 503);

    let socket = PiSocket::bind(&instance);
    let send = |bridge: &Bridge, path, body: &Value, reply, status| {
        thread::scope(|scope| {
            let pi = scope.spawn(|| socket.reply_once(reply));
            let (actual, headers, response) = bridge.post_json(path, body);
            assert_eq!(actual, status, "{path}: {response}");
            assert!(headers.contains("cache-control: no-store\r\n"));
            let mut expected = body.clone();
            expected.as_object_mut().unwrap().remove("bridgeRevision");
            expected["op"] = json!(if path == LIST {
                "listHistory"
            } else {
                "navigateHistory"
            });
            assert_eq!(pi.join().unwrap(), expected);
            assert_eq!(
                socket.listener.accept().unwrap_err().kind(),
                std::io::ErrorKind::WouldBlock
            );
            if status != 200 {
                assert!(response.is_empty());
            }
            if status == 204 {
                assert!(!headers.contains("content-length:"));
            }
            response
        })
    };
    let empty = json!({"status":"ok", "revision":revision, "currentId":null, "nodes":[]});
    let pending = json!({
        "status":"ok", "revision":revision, "currentId":"side-2",
        "nodes":[
            {"id":"root_1", "parentId":null, "label":"π"},
            {"id":"side-2", "parentId":"root_1", "label":"Earlier question"}
        ],
        "navigation":{"id":operation, "state":"pending"}
    });
    for (reply, status) in [
        (None, 503),
        (Some(json!({"status":"unavailable"})), 404),
        (Some(json!({"status":"conflict"})), 409),
        (Some(json!({"status":"blocked"})), 409),
        (Some(json!({"status":"ok", "extra":1})), 503),
        (Some(json!({"status":"ok"})), 204),
    ] {
        send(&writer, NAVIGATE, &navigate, reply, status);
    }
    for reply in [&empty, &pending] {
        let response = send(&reader, LIST, &list, Some(reply.clone()), 200);
        let mut expected = reply.clone();
        expected.as_object_mut().unwrap().remove("status");
        assert_eq!(serde_json::from_str::<Value>(&response).unwrap(), expected);
    }
    for (reply, status) in [
        (json!({"status":"unavailable"}), 404),
        (json!({"status":"conflict"}), 409),
        (json!({"status":"blocked"}), 409),
    ] {
        send(&reader, LIST, &list, Some(reply), status);
    }
    let node = |id, parent, label: &str| json!({"id":id, "parentId":parent, "label":label});
    for nodes in [
        vec![node("root_1", Some("missing"), "label")],
        vec![node("root_1", Some("root_1"), "label")],
        vec![
            node("side-2", Some("root_1"), "label"),
            node("root_1", None, "label"),
        ],
        vec![
            node("root_1", None, "label"),
            node("root_1", None, "duplicate"),
        ],
        vec![node("root.1", None, "label")],
        vec![node("root_1", None, "")],
        vec![node("root_1", None, &"π".repeat(129))],
        vec![node("root_1", None, "control\ncharacter")],
        vec![node("root_1", None, "format\u{200d}character")],
        vec![node("root_1", None, "line\u{2028}separator")],
        (0..513)
            .map(|id| json!({"id":id.to_string(), "parentId":null, "label":"label"}))
            .collect(),
    ] {
        let mut invalid = empty.clone();
        invalid["nodes"] = json!(nodes);
        send(&reader, LIST, &list, Some(invalid), 503);
    }
    for (path, value) in [
        ("/revision", json!("A".repeat(32))),
        ("/currentId", json!("missing")),
        ("/navigation/id", json!("short")),
        ("/navigation/state", json!("done")),
        ("/navigation", Value::Null),
    ] {
        let mut invalid = pending.clone();
        *invalid.pointer_mut(path).unwrap() = value;
        send(&reader, LIST, &list, Some(invalid), 503);
    }
    for (path, key) in [("", "currentId"), ("/nodes/0", "parentId")] {
        let mut invalid = pending.clone();
        invalid
            .pointer_mut(path)
            .unwrap()
            .as_object_mut()
            .unwrap()
            .remove(key);
        send(&reader, LIST, &list, Some(invalid), 503);
    }
}

#[test]
fn opening_pi_chat_can_clear_only_the_observed_unread_event() {
    let tmux = Tmux::new();
    start_activity_session(&tmux);
    let split = tmux.run(&[
        "split-window",
        "-dP",
        "-F",
        "#{pane_id}",
        "-t",
        "work:",
        "/bin/sleep 300",
    ]);
    tmux.name_pane(&split, "sibling");
    let bridge = Bridge::start(&tmux);
    let snapshot: Value = serde_json::from_str(&bridge.request("GET", SNAPSHOT, "", "").1).unwrap();
    let workspace = &snapshot["workspace"];
    let sibling = panes(workspace)
        .iter()
        .find(|pane| pane["paneId"] == split)
        .unwrap();
    let target = target_for_pane(workspace, sibling);
    let pane = target["paneId"].as_str().unwrap();
    let instance = uuid::Uuid::new_v4().simple().to_string();
    tmux.run(&[
        "set-option",
        "-p",
        "-t",
        pane,
        "@glowkin-chat",
        &format!("active:{instance}"),
    ]);
    let source = "a".repeat(32);
    let token = format!("{source}{}", "b".repeat(32));
    let newer = format!("{source}{}", "c".repeat(32));
    let publish = |token: &str| {
        let expiry = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
            + 60;
        let value = format!("{expiry}|{pane}:done|{pane}={token}|+{pane}_+%0_");
        tmux.run(&["set-option", "-s", "@glowkin-pi-signals", &value]);
        value
    };
    let first = publish(&token);
    let body = target.to_string();
    let request_headers = format!(
        "Content-Type: application/json\r\nContent-Length: {}\r\nx-glowkin-pi-unread: 1\r\n",
        body.len()
    );
    let socket = PiSocket::bind(&instance);
    for (reply_source, expect_token) in [("d".repeat(32), false), (source, true)] {
        let reply = json!({
            "status":"ok", "instanceId":instance, "draftRevision":"d".repeat(32),
            "draft":null, "activity":"idle", "queued":false, "subagents":null,
            "messages":[], "signalSource":reply_source
        });
        thread::scope(|scope| {
            let pi = scope.spawn(|| socket.reply_once(Some(reply)));
            let (status, headers, _) =
                bridge.raw_request("POST", READ_PI_CHAT, &request_headers, &body);
            assert_eq!(status, 200);
            assert_eq!(pi.join().unwrap()["includeSignalSource"], true);
            assert_eq!(
                headers.contains(&format!("x-glowkin-pi-unread: {token}\r\n")),
                expect_token
            );
        });
    }
    let signals = || tmux.run(&["show-options", "-sv", "@glowkin-pi-signals"]);
    assert_eq!(signals(), first); // Reading chat does not itself acknowledge the event.
    let current = publish(&newer);
    let mut ack = target.clone();
    ack["bridgeRevision"] = snapshot["revision"].clone();
    ack["instanceId"] = json!(instance);
    ack["token"] = json!(token);
    let path = "/v1/workspace/ack-pi-unread";
    assert_eq!(bridge.post_json(path, &ack).0, 204);
    assert_eq!(signals(), current); // A newer event must keep its dot.
    ack["token"] = json!(newer);
    assert_eq!(bridge.post_json(path, &ack).0, 204);
    assert_eq!(signals(), current.replace(&format!("+{pane}_"), ""));
}

#[test]
fn draft_stream_pins_the_trusted_socket_and_preserves_input_gating_and_legacy_edits() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "pi",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:pi", "pi");
    let disabled = Bridge::start(&tmux);
    let enabled = Bridge::start_with_input(&tmux);
    let snapshot = |bridge: &Bridge| -> Value {
        serde_json::from_str(&bridge.request("GET", SNAPSHOT, "", "").1).unwrap()
    };
    // Capture revisions before installing the one-shot Pi socket; a live inventory can probe it.
    let disabled_revision = snapshot(&disabled)["revision"].clone();
    let initial = snapshot(&enabled);
    let mut target = pane_target(&initial["workspace"], "pi");
    let instance = uuid::Uuid::new_v4().simple().to_string();
    target["instanceId"] = json!(instance);
    target["bridgeRevision"] = initial["revision"].clone();
    let pane = target["paneId"].as_str().unwrap();
    let mark = |id: &str| {
        tmux.run(&[
            "set-option",
            "-p",
            "-t",
            pane,
            "@glowkin-chat",
            &format!("active:{id}"),
        ])
    };
    mark(&instance);
    let socket = PiSocket::bind(&instance);

    let mut stale = target.clone();
    for (field, value) in [
        ("bridgeRevision", json!("stale")),
        ("instanceId", json!("d".repeat(32))),
        ("paneId", json!("%9999")),
    ] {
        stale[field] = value;
        assert_eq!(enabled.post_json(STREAM_PI_DRAFT, &stale).0, 409);
        stale = target.clone();
    }
    let body = target.to_string();
    let headers = format!(
        "Content-Type: application/json\r\nContent-Length: {}\r\nOrigin: https://untrusted.invalid\r\n",
        body.len()
    );
    assert_eq!(
        enabled
            .raw_request("POST", STREAM_PI_DRAFT, &headers, &body)
            .0,
        403
    );
    fs::set_permissions(&socket.path, fs::Permissions::from_mode(0o660)).unwrap();
    assert_eq!(enabled.post_json(STREAM_PI_DRAFT, &target).0, 503);
    fs::set_permissions(&socket.path, fs::Permissions::from_mode(0o600)).unwrap();
    assert_eq!(
        socket.listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );

    let revision = "a".repeat(32);
    let next = "b".repeat(32);
    let frame = json!({"instanceId":instance,"draftRevision":revision,"editable":true,"sendable":true,"draft":"draft π"});
    let metadata =
        json!({"instanceId":instance,"draftRevision":next,"editable":false,"sendable":false});
    let mut expected = target.clone();
    expected.as_object_mut().unwrap().remove("bridgeRevision");
    expected["op"] = json!("subscribe");
    for (bridge, input_enabled, revision) in [
        (&enabled, true, initial["revision"].clone()),
        (&disabled, false, disabled_revision),
    ] {
        let mut request = target.clone();
        request["bridgeRevision"] = revision;
        thread::scope(|scope| {
            let pi = scope.spawn(|| {
                let (seen, mut conn) = socket.accept_request();
                assert_eq!(seen, expected);
                writeln!(conn, "{frame}\n{metadata}").unwrap();
                // The bridge must close its Unix subscription on HTTP disconnect.
                assert_eq!(conn.read(&mut [0]).unwrap(), 0);
            });
            let mut reader = BufReader::new(bridge.connect_request(
                "POST",
                STREAM_PI_DRAFT,
                &format!(
                    "Content-Type: application/json\r\nContent-Length: {}\r\n",
                    request.to_string().len()
                ),
                &request.to_string(),
            ));
            let mut response_headers = String::new();
            loop {
                let mut line = String::new();
                assert_ne!(reader.read_line(&mut line).unwrap(), 0);
                if line == "\r\n" {
                    break;
                }
                response_headers.push_str(&line);
            }
            assert!(response_headers.starts_with("HTTP/1.1 200 OK\r\n"));
            assert!(response_headers.contains("content-type: application/x-ndjson\r\n"));
            assert!(response_headers.contains("cache-control: no-store\r\n"));
            assert!(response_headers.contains("transfer-encoding: chunked\r\n"));
            let mut content = Vec::new();
            while content.iter().filter(|byte| **byte == b'\n').count() < 2 {
                let mut size = String::new();
                reader.read_line(&mut size).unwrap();
                let size = usize::from_str_radix(size.trim(), 16).unwrap();
                assert_ne!(size, 0);
                let mut chunk = vec![0; size + 2];
                reader.read_exact(&mut chunk).unwrap();
                assert_eq!(&chunk[size..], b"\r\n");
                content.extend(&chunk[..size]);
            }
            let frames: Vec<Value> = String::from_utf8(content)
                .unwrap()
                .lines()
                .map(|line| serde_json::from_str(line).unwrap())
                .collect();
            let mut first = frame.clone();
            first["editable"] = json!(input_enabled);
            first["sendable"] = json!(input_enabled);
            assert_eq!(frames, [first, metadata.clone()]);
            drop(reader);
            pi.join().unwrap();
        });
    }

    let mut wrong_instance = frame.clone();
    wrong_instance["instanceId"] = json!("d".repeat(32));
    let mut oversized = frame.clone();
    oversized["draft"] = json!("π".repeat(8_193));
    for (rejected, status) in [
        (json!({"status":"unavailable"}), 404), // Old Pi extension.
        (json!({"status":"conflict"}), 409),    // Matching instance, pane is blocked.
        (wrong_instance, 503),
        (metadata.clone(), 503), // Required initial text missing.
        (oversized, 503),
    ] {
        thread::scope(|scope| {
            let pi = scope.spawn(|| socket.reply_once(Some(rejected)));
            assert_eq!(enabled.post_json(STREAM_PI_DRAFT, &target).0, status);
            assert_eq!(pi.join().unwrap(), expected);
        });
    }

    let mut edit = target.clone();
    edit["draftRevision"] = json!(revision);
    edit["text"] = json!("phone\nπ");
    let body = edit.to_string();
    let headers = format!(
        "Content-Type: application/json\r\nContent-Length: {}\r\nX-Glowkin-Draft-Revision: 1\r\n",
        body.len()
    );
    assert_eq!(
        disabled
            .raw_request("POST", EDIT_PI_DRAFT, &headers, &body)
            .0,
        403
    );
    thread::scope(|scope| {
        let pi =
            scope.spawn(|| socket.reply_once(Some(json!({"status":"ok","draftRevision":next}))));
        let (status, response_headers, response_body) =
            enabled.raw_request("POST", EDIT_PI_DRAFT, &headers, &body);
        assert_eq!(status, 204);
        assert!(response_headers.contains(&format!("x-glowkin-draft-revision: {next}\r\n")));
        assert!(response_body.is_empty());
        let mut expected = edit.clone();
        expected.as_object_mut().unwrap().remove("bridgeRevision");
        expected["op"] = json!("edit");
        expected["includeRevision"] = json!(true);
        assert_eq!(pi.join().unwrap(), expected);
    });
    thread::scope(|scope| {
        let pi = scope.spawn(|| socket.reply_once(Some(json!({"status":"ok"}))));
        assert_eq!(
            enabled
                .raw_request("POST", EDIT_PI_DRAFT, &headers, &body)
                .0,
            503
        );
        assert_eq!(pi.join().unwrap()["includeRevision"], true);
    });
    thread::scope(|scope| {
        let pi = scope.spawn(|| socket.reply_once(Some(json!({"status":"ok"}))));
        let (status, headers, body) = enabled.post_json(EDIT_PI_DRAFT, &edit);
        assert_eq!(status, 204);
        assert!(!headers.contains("x-glowkin-draft-revision"));
        assert!(body.is_empty());
        assert!(pi.join().unwrap().get("includeRevision").is_none());
    });
    mark(&"d".repeat(32));
    assert_eq!(
        enabled
            .raw_request("POST", EDIT_PI_DRAFT, &headers, &body)
            .0,
        409
    );
    assert_eq!(enabled.post_json(STREAM_PI_DRAFT, &target).0, 409);
    assert_eq!(
        socket.listener.accept().unwrap_err().kind(),
        std::io::ErrorKind::WouldBlock
    );
}

struct PiSocket {
    listener: UnixListener,
    path: PathBuf,
}

impl PiSocket {
    fn bind(instance_id: &str) -> Self {
        // Same guarded socket directory as the extension, with a unique test instance.
        // SAFETY: geteuid has no arguments or memory preconditions.
        let uid = unsafe { libc::geteuid() };
        let dir = PathBuf::from(format!("/tmp/glowkin-chat-{uid}"));
        if let Err(error) = fs::DirBuilder::new().mode(0o700).create(&dir) {
            assert_eq!(error.kind(), std::io::ErrorKind::AlreadyExists);
        }
        let path = dir.join(format!("{instance_id}.sock"));
        let listener = UnixListener::bind(&path).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        listener.set_nonblocking(true).unwrap();
        Self { listener, path }
    }

    fn reply_once(&self, reply: Option<Value>) -> Value {
        let (request, mut stream) = self.accept_request();
        if let Some(reply) = reply {
            writeln!(stream, "{reply}").unwrap();
        }
        request
    }

    fn accept_request(&self) -> (Value, UnixStream) {
        let deadline = Instant::now() + TIMEOUT;
        let stream = loop {
            match self.listener.accept() {
                Ok((stream, _)) => break stream,
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                    assert!(Instant::now() < deadline, "bridge never connected to Pi");
                    thread::sleep(Duration::from_millis(5));
                }
                Err(error) => panic!("Pi accept failed: {error}"),
            }
        };
        stream.set_read_timeout(Some(TIMEOUT)).unwrap();
        let mut stream = BufReader::new(stream);
        let mut line = String::new();
        stream.read_line(&mut line).unwrap();
        (serde_json::from_str(&line).unwrap(), stream.into_inner())
    }
}

impl Drop for PiSocket {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

#[test]
fn inventory_lists_unnamed_panes_and_uses_only_exact_pane_local_names() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "Existing editor",
        "-c",
        tmux.dir.to_str().unwrap(),
        "/bin/sleep 300",
    ]);
    tmux.run(&["set-option", "-gw", "@glowkin-name", "Global window name"]);
    tmux.run(&[
        "set-option",
        "-w",
        "-t",
        "@0",
        "@glowkin-name",
        "Inherited name",
    ]);
    let bridge = Bridge::start(&tmux);
    let initial = bridge.workspace();
    let target = open_target(&initial);
    assert_eq!(initial["session"]["name"], "work");
    let [pane] = panes(&initial) else {
        panic!("expected one pane: {initial}");
    };
    assert!(pane.get("name").is_none());
    assert_eq!(pane["mode"], "terminal");
    assert_eq!(pane["workingDirectory"], tmux.dir.to_str().unwrap());
    let initial_pane_target = target_for_pane(&initial, pane);
    assert_eq!(bridge.read(&initial_pane_target, "").0, 200);

    tmux.name_pane("%0", "Editor");
    let first = bridge.workspace();
    assert_eq!(panes(&first).len(), 1);
    let editor_target = pane_target(&first, "Editor");
    assert_eq!(editor_target, initial_pane_target);
    let editor_window = editor_target["windowId"].as_str().unwrap();
    tmux.run(&["rename-window", "-t", editor_window, "Renamed editor"]);
    assert_eq!(bridge.workspace(), first);

    // Keep an unnamed pane between two named ones to exercise metadata alignment.
    let unnamed = tmux.run(&[
        "split-window",
        "-dP",
        "-F",
        "#{pane_id}",
        "-t",
        editor_window,
        "-c",
        "/",
        "/bin/sleep 300",
    ]);
    tmux.name_pane(&unnamed, "");
    tmux.run(&[
        "set-option",
        "-p",
        "-t",
        &unnamed,
        "@glowkin-chat",
        "active:invalid",
    ]);
    let name = "Literal\tname\\#{window_name}\nsignals\n@999\t%999\t1";
    let sibling = tmux.start_named_pane(
        name,
        &[
            "split-window",
            "-d",
            "-t",
            &unnamed,
            "-c",
            tmux.dir.to_str().unwrap(),
            "/bin/sleep 300",
        ],
    );
    let refreshed = bridge.workspace();
    assert_eq!(open_target(&refreshed), target);
    assert_eq!(panes(&refreshed).len(), 3);
    let unnamed_pane = panes(&refreshed)
        .iter()
        .find(|pane| pane["paneId"] == unnamed)
        .unwrap();
    assert!(unnamed_pane.get("name").is_none());
    assert!(unnamed_pane.get("mode").is_none());
    assert!(unnamed_pane.get("workingDirectory").is_none());
    assert_eq!(pane_target(&refreshed, "Editor"), editor_target);
    let pane = pane_named(&refreshed, name);
    assert_eq!(pane["paneId"], sibling);
    assert_eq!(pane["windowId"], editor_window);
    assert_eq!(pane["mode"], "terminal");
    assert_eq!(pane["folder"], pane_named(&refreshed, "Editor")["folder"]);

    tmux.run(&["set-option", "-pu", "-t", "%0", "@glowkin-name"]);
    let after_unset = bridge.workspace();
    assert_eq!(panes(&after_unset).len(), 3);
    let editor = panes(&after_unset)
        .iter()
        .find(|pane| pane["paneId"] == editor_target["paneId"])
        .unwrap();
    assert!(editor.get("name").is_none());
    assert_eq!(target_for_pane(&after_unset, editor), editor_target);
    assert_eq!(bridge.read(&editor_target, "").0, 200);
}

#[test]
fn snapshot_groups_exact_working_directories_without_changing_pane_targets() {
    let tmux = Tmux::new();
    let left = tmux.dir.join("private-left/project");
    let right = tmux.dir.join("private-right/project");
    let raw = tmux
        .dir
        .join(OsStr::from_bytes(b"parent\n@999\t\\\xff"))
        .join("project");
    let other_raw = tmux
        .dir
        .join(OsStr::from_bytes(b"parent\n@999\t\\\xfe"))
        .join("project");
    let unsafe_name = tmux.dir.join("bad\nname");
    let blank = tmux.dir.join(" \t");
    let invalid_name = tmux.dir.join(OsStr::from_bytes(b"bad\xffname"));
    let deleted = tmux.dir.join("deleted");
    let looks_deleted = tmux.dir.join("deleted (deleted)");
    fs::create_dir_all(&left).unwrap();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "moving",
        "-c",
        left.to_str().unwrap(),
        "/bin/sh",
        "-i",
    ]);
    tmux.name_pane("work:moving", "moving");
    for (name, path) in [
        ("left", &left),
        ("right", &right),
        ("raw", &raw),
        ("same raw", &raw),
        ("other raw", &other_raw),
        ("unsafe name", &unsafe_name),
        ("blank", &blank),
        ("invalid name", &invalid_name),
        ("deleted", &deleted),
        ("looks deleted", &looks_deleted),
        ("split", &left),
    ] {
        fs::create_dir_all(path).unwrap();
        tmux.new_window_at(name, path);
    }
    fs::remove_dir(&deleted).unwrap();
    let split = tmux.run(&[
        "split-window",
        "-dP",
        "-F",
        "#{pane_id}",
        "-t",
        "work:split",
        "-c",
        right.to_str().unwrap(),
        "/bin/sleep 300",
    ]);
    tmux.name_pane(&split, "split");
    tmux.run(&[
        "set-hook",
        "-g",
        "after-capture-pane",
        "select-window -t work:left",
    ]);

    let bridge = Bridge::start(&tmux);
    let first = bridge.workspace();
    assert_eq!(ready_windows(&first), tmux.windows());
    let folder = |name| pane_named(&first, name)["folder"].clone();
    for name in ["moving", "left", "right", "raw", "same raw", "other raw"] {
        assert_eq!(folder(name)["name"], "project", "{name}");
        assert!(!folder(name)["key"].as_str().unwrap().is_empty());
    }
    assert_eq!(folder("moving"), folder("left"));
    assert_eq!(folder("raw"), folder("same raw"));
    let keys: std::collections::HashSet<_> = ["left", "right", "raw", "other raw"]
        .map(|name| folder(name)["key"].as_str().unwrap().to_owned())
        .into_iter()
        .collect();
    assert_eq!(keys.len(), 4);
    assert!(
        pane_named(&first, "left")["eligible"] == false,
        "folder is independent of read eligibility"
    );
    let siblings: Vec<_> = panes(&first)
        .iter()
        .filter(|pane| pane["name"] == "split")
        .collect();
    assert_eq!(siblings.len(), 2);
    for pane in siblings {
        let expected = if pane["paneId"] == split {
            "right"
        } else {
            "left"
        };
        assert_eq!(pane["folder"], folder(expected));
    }
    for name in [
        "unsafe name",
        "blank",
        "invalid name",
        "deleted",
        "looks deleted",
    ] {
        assert!(pane_named(&first, name).get("folder").is_none(), "{name}");
    }
    let body = first.to_string();
    for secret in [
        "private-left",
        "private-right",
        "@999",
        tmux.dir.to_str().unwrap(),
    ] {
        assert!(!body.contains(secret), "leaked {secret}");
    }

    tmux.run(&["set-hook", "-gu", "after-capture-pane"]);
    let eligible = bridge.workspace();
    assert_eq!(
        pane_named(&eligible, "moving")["workingDirectory"],
        left.to_str().unwrap()
    );
    for name in [
        "raw",
        "same raw",
        "other raw",
        "unsafe name",
        "blank",
        "invalid name",
        "deleted",
        "looks deleted",
    ] {
        assert!(
            pane_named(&eligible, name)
                .get("workingDirectory")
                .is_none(),
            "{name}"
        );
    }
    let target = pane_target(&eligible, "moving");
    let pane = target["paneId"].as_str().unwrap();
    tmux.run(&[
        "send-keys",
        "-l",
        "-t",
        pane,
        &format!("cd '{}' && printf '%s%s\\n' moved- proof", right.display()),
    ]);
    tmux.run(&["send-keys", "-t", pane, "Enter"]);
    tmux.wait_for_screen(pane, "moved-proof");
    let next = bridge.workspace();
    assert_eq!(
        pane_named(&next, "moving")["folder"],
        pane_named(&next, "right")["folder"]
    );
    assert_ne!(
        pane_named(&next, "moving")["folder"],
        pane_named(&next, "left")["folder"]
    );
    assert_eq!(
        pane_named(&next, "moving")["workingDirectory"],
        right.to_str().unwrap()
    );
    assert_eq!(pane_target(&next, "moving"), target);
    let (status, screen) = bridge.read(&target, "");
    assert_eq!(status, 200);
    assert!(screen.contains("moved-proof"));
    assert!(
        !bridge
            .read(&pane_target(&next, "right"), "")
            .1
            .contains("moved-proof")
    );
}

#[test]
fn snapshot_reports_only_live_signals_for_exact_eligible_panes_on_its_server() {
    let tmux = Tmux::new();
    start_activity_session(&tmux);
    let other_server = Tmux::new();
    start_activity_session(&other_server);
    let set_signals =
        |tmux: &Tmux, value: &str| tmux.run(&["set-option", "-s", "@glowkin-pi-signals", value]);
    let set_topics =
        |tmux: &Tmux, value: &str| tmux.run(&["set-option", "-s", "@glowkin-pi-topics", value]);
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let live = now + 60;
    set_signals(&other_server, &format!("{live}|%0:permission|"));
    set_topics(&other_server, "|%0_Other server|");
    let bridge = Bridge::start(&tmux);
    tmux.run(&[
        "set-option",
        "-g",
        "@glowkin-pi-signals",
        &format!("{live}|%0:done|"),
    ]);
    let baseline = bridge.workspace();
    assert_eq!(pane_named(&baseline, "work")["paneId"], "%0");
    assert!(pane_named(&baseline, "work").get("activity").is_none());

    let names = [
        "idle",
        "done",
        "input",
        "permission",
        "future",
        "duplicate",
        "split",
        "plain",
    ];
    for name in names {
        tmux.run(&[
            "new-window",
            "-d",
            "-t",
            "work:",
            "-n",
            name,
            "/bin/sleep 300",
        ]);
        tmux.name_pane(&format!("work:{name}"), name);
    }
    tmux.start_named_pane(
        "split",
        &["split-window", "-d", "-t", "work:split", "/bin/sleep 300"],
    );
    let baseline = bridge.workspace();
    let records = "%4:permission|%0:busy|%2:done|%3:needs_input|%1:idle|%5:working|%6:idle|%6:done|%7:busy|%9:done|%08:idle|bad|";
    let hooks = ["after-list-windows", "after-display-message"];
    for hook in hooks {
        tmux.run(&[
            "set-hook",
            "-g",
            hook,
            "rename-window -t work:work hook-ran",
        ]);
    }
    set_signals(&tmux, &format!("{live}|{records}+%2_\n\t|%8:idle|"));
    tmux.run(&["set-option", "-g", "@glowkin-pi-topics", "|%0_Wrong scope|"]);
    assert!(
        pane_named(&bridge.workspace(), "work")
            .get("topic")
            .is_none()
    );

    let max_topic = "é".repeat(32);
    let overlong = "é".repeat(33);
    let topic = "Fix Android_2 / reconnect.v1-Ⅳ";
    set_topics(
        &tmux,
        &format!(
            "|%0_{topic}|%1_{max_topic}|%2_bad:\nend-topics\n|%3_{overlong}|%4_first|%4_second|%5_Unknown activity|%6_Duplicate activity|%7_Original split|%9_Other split|%8_No exact activity|"
        ),
    );
    let mut snapshot = bridge.workspace();
    for (name, activity) in [
        ("work", "busy"),
        ("idle", "idle"),
        ("done", "done"),
        ("input", "needs_input"),
        ("permission", "permission"),
    ] {
        assert_eq!(pane_named(&snapshot, name)["activity"], activity, "{name}");
        assert_eq!(pane_target(&snapshot, name), pane_target(&baseline, name));
    }
    for name in ["future", "duplicate", "plain"] {
        assert!(
            pane_named(&snapshot, name).get("activity").is_none(),
            "{name}"
        );
    }
    assert_eq!(pane_named(&snapshot, "work")["topic"], topic);
    assert_eq!(pane_named(&snapshot, "idle")["topic"], max_topic);
    for (id, topic, activity) in [
        ("%7", "Original split", "busy"),
        ("%9", "Other split", "done"),
    ] {
        let pane = panes(&snapshot)
            .iter()
            .find(|pane| pane["paneId"] == id)
            .unwrap();
        assert_eq!(pane["name"], "split");
        assert_eq!(pane["topic"], topic);
        assert_eq!(pane["activity"], activity);
    }
    for name in [
        "done",
        "input",
        "permission",
        "future",
        "duplicate",
        "plain",
    ] {
        assert!(pane_named(&snapshot, name).get("topic").is_none(), "{name}");
    }
    for window in snapshot["session"]["panes"].as_array_mut().unwrap() {
        let fields = window.as_object_mut().unwrap();
        fields.remove("activity");
        fields.remove("topic");
    }
    assert_eq!(snapshot, baseline);

    tmux.run(&["select-pane", "-t", "%9"]);
    tmux.run(&[
        "set-hook",
        "-g",
        "after-capture-pane",
        "rename-window -t work:work hook-ran",
    ]);
    let snapshot = bridge.workspace();
    assert_eq!(
        panes(&snapshot)
            .iter()
            .find(|pane| pane["paneId"] == "%9")
            .unwrap()["topic"],
        "Other split"
    );
    assert_eq!(pane_named(&snapshot, "work")["topic"], topic);
    assert_eq!(pane_named(&snapshot, "work")["eligible"], false);
    tmux.run(&["set-hook", "-gu", "after-capture-pane"]);

    for option in [
        format!("{now}|{records}"),
        format!("bad|{records}"),
        format!("{live}|%0:busy"),
    ] {
        set_signals(&tmux, &option);
        assert_eq!(bridge.workspace(), baseline);
    }
    set_signals(&tmux, &format!("{live}|{records}"));
    tmux.run(&[
        "set-hook",
        "-g",
        "after-show-options[18765]",
        "rename-window -t work:work hook-ran",
    ]);
    assert_eq!(bridge.workspace(), baseline);
    tmux.run(&["set-hook", "-gu", "after-show-options[18765]"]);
    tmux.run(&["set-option", "-su", "@glowkin-pi-signals"]);
    assert_eq!(bridge.workspace(), baseline);
}

fn start_activity_session(tmux: &Tmux) {
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "work",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:work", "work");
}

#[test]
fn oversized_signal_option_does_not_displace_grouped_inventory() {
    let tmux = Tmux::new();
    start_activity_session(&tmux);
    let padding = "w".repeat(5400);
    for _ in 0..11 {
        tmux.start_named_pane(
            &padding,
            &["new-window", "-d", "-t", "work:", "/bin/sleep 300"],
        );
    }
    let bridge = Bridge::start_with_input(&tmux);
    let baseline = bridge.request("GET", SNAPSHOT, "", "");
    let snapshot: Value = serde_json::from_str(&baseline.1).unwrap();
    assert_eq!(baseline.0, 200);
    assert_eq!(snapshot["paneInputEnabled"], true);
    let work = pane_named(&snapshot["workspace"], "work");
    assert_eq!(work["paneId"], "%0");
    assert!(work.get("folder").is_some());
    let lease = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
        + 60;
    let set_signals = |tail: &str| {
        tmux.run(&[
            "set-option",
            "-s",
            "@glowkin-pi-signals",
            &format!("{lease}|%0:busy|{tail}"),
        ]);
    };
    set_signals("");
    assert_eq!(pane_named(&bridge.workspace(), "work")["activity"], "busy");
    let live_snapshot = bridge.request("GET", SNAPSHOT, "", "");
    tmux.run(&[
        "set-option",
        "-s",
        "@glowkin-pi-topics",
        &format!("|%0_Title{}|", "|%1_padding".repeat(1000)),
    ]);
    assert_eq!(bridge.request("GET", SNAPSHOT, "", ""), live_snapshot);
    tmux.run(&["set-option", "-su", "@glowkin-pi-topics"]);
    set_signals(&"+%0_".repeat(2000));
    assert_eq!(bridge.request("GET", SNAPSHOT, "", ""), baseline);
}

#[test]
fn over_limit_tmux_folder_output_keeps_pane_ids_and_input_capability() {
    let tmux = Tmux::new();
    let mut dir = tmux.dir.clone();
    for _ in 0..14 {
        dir.push("p".repeat(250));
    }
    dir.push("project");
    fs::create_dir_all(&dir).unwrap();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    tmux.new_window_at("project", &dir);
    let bridge = Bridge::start_with_input(&tmux);
    assert_eq!(
        pane_named(&bridge.workspace(), "project")["folder"]["name"],
        "project"
    );
    for i in 0..20 {
        tmux.new_window_at(&format!("project-{i}"), &dir);
    }
    assert!(
        tmux.run(&["list-windows", "-a", "-F", "#{q:pane_current_path}"])
            .len()
            > 65536
    );
    let (status, body) = bridge.request("GET", SNAPSHOT, "", "");
    assert_eq!(status, 200);
    let snapshot: Value = serde_json::from_str(&body).unwrap();
    assert_eq!(snapshot["paneInputEnabled"], true);
    let workspace = &snapshot["workspace"];
    assert_eq!(ready_windows(workspace), tmux.windows());
    for window in panes(workspace) {
        assert!(window.get("folder").is_none());
        let id = window["windowId"].as_str().unwrap();
        assert_eq!(
            window["paneId"],
            tmux.run(&["display-message", "-p", "-t", id, "#{pane_id}"])
        );
    }
}

#[test]
fn opening_a_shell_creates_one_interactive_home_window_and_leaves_panes_alive() {
    let tmux = Tmux::new();
    tmux.start_named_pane("existing", &[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "existing",
        "-c",
        tmux.dir.to_str().unwrap(),
        "/bin/sh -c 'if IFS= read -r line; then touch existing-pane-received-input; fi; exec /bin/sleep 300'",
    ]);
    tmux.run(&["set-option", "-g", "default-shell", "/bin/sh"]);
    tmux.run(&[
        "set-option",
        "-t",
        "work",
        "default-command",
        "/bin/sleep 300",
    ]);
    let panes_before = tmux.panes();
    let before = tmux.windows();
    let mut bridge = Bridge::start(&tmux);
    let workspace = bridge.workspace();
    let target = open_target(&workspace);
    let browser_status = bridge.open(&target, Some("http://untrusted.example"));
    assert!(
        !(200..300).contains(&browser_status),
        "browser-origin POST returned {browser_status}"
    );
    assert_eq!(
        tmux.windows(),
        before,
        "browser-origin POST opened a window"
    );

    assert_eq!(bridge.open(&target, None), 204);
    let after = tmux.windows();
    assert_eq!(
        after.len(),
        before.len() + 1,
        "expected one new window: {after:?}"
    );
    let new_window = after.keys().find(|id| !before.contains_key(*id)).unwrap();

    // Probe only the new pane. A sleeping process (the tmux default-command) cannot answer.
    tmux.run(&[
        "send-keys",
        "-t",
        new_window,
        "-l",
        "if test -t 0; then printf '%s\\n' \"$-\" \"$PWD\" > .glowkin-shell-probe; fi",
    ]);
    tmux.run(&["send-keys", "-t", new_window, "Enter"]);
    let probe = tmux.dir.join("home/.glowkin-shell-probe");
    let deadline = Instant::now() + TIMEOUT;
    let (flags, cwd) = loop {
        if let Ok(text) = fs::read_to_string(&probe) {
            let lines: Vec<_> = text.lines().collect();
            if lines.len() == 2 && text.ends_with('\n') {
                break (lines[0].to_owned(), PathBuf::from(lines[1]));
            }
        }
        assert!(
            Instant::now() < deadline,
            "new window {new_window} did not run a shell on a tty at HOME; panes: {}",
            tmux.panes()
        );
        thread::sleep(Duration::from_millis(10));
    };
    assert!(
        flags.contains('i'),
        "expected interactive shell, got flags {flags:?}"
    );
    assert_eq!(cwd, tmux.dir.join("home"));
    let refreshed = bridge.workspace();
    assert_eq!(open_target(&refreshed), target);
    assert_eq!(panes(&refreshed).len(), 2);
    let new_pane = panes(&refreshed)
        .iter()
        .find(|pane| pane["windowId"] == new_window.as_str())
        .unwrap();
    assert!(new_pane.get("name").is_none());
    assert_eq!(new_pane["mode"], "terminal");
    assert_eq!(new_pane["workingDirectory"], cwd.to_str().unwrap());

    // Every HTTP request closed its connection. Stopping the bridge must also spare all panes.
    let panes_after = tmux.panes();
    for existing in panes_before.lines() {
        assert!(
            panes_after.lines().any(|line| line == existing),
            "lost existing pane {existing}: {panes_after}"
        );
    }
    assert_eq!(
        panes_after.lines().count(),
        panes_before.lines().count() + 1
    );
    bridge.stop();
    assert_eq!(
        tmux.panes(),
        panes_after,
        "bridge shutdown changed the running tmux panes"
    );
    assert!(
        !tmux.dir.join("existing-pane-received-input").exists(),
        "open-shell sent input to the existing pane"
    );
}

#[test]
fn rejects_multiple_missing_and_stale_targets_without_opening_elsewhere() {
    let tmux = Tmux::new();
    tmux.run(&["new-session", "-d", "-s", "original", "/bin/sleep 300"]);
    let bridge = Bridge::start(&tmux);
    let original = open_target(&bridge.workspace());

    tmux.run(&["new-session", "-d", "-s", "other", "/bin/sleep 300"]);
    assert_eq!(bridge.workspace()["status"], "multiple_sessions");
    assert_rejected_without_changes(&bridge, &tmux, &original);

    tmux.run(&["kill-session", "-t", "original"]);
    let other = open_target(&bridge.workspace());
    assert_ne!(original["sessionId"], other["sessionId"]);
    assert_rejected_without_changes(&bridge, &tmux, &original);

    tmux.run(&["set-option", "-s", "exit-empty", "off"]);
    tmux.run(&["kill-session", "-t", "other"]);
    assert_eq!(bridge.workspace()["status"], "no_session");
    assert_eq!(bridge.open(&other, None), 409);
    assert_eq!(
        bridge.workspace()["status"],
        "no_session",
        "POST must not start a session"
    );

    tmux.run(&["kill-server"]);
    let deadline = Instant::now() + TIMEOUT;
    while tmux.server_is_running() {
        assert!(
            Instant::now() < deadline,
            "private tmux server did not stop"
        );
        thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(bridge.open(&other, None), 409, "tmux server is unavailable");
    assert!(
        !tmux.server_is_running(),
        "POST must not start a tmux server"
    );

    // A new tmux server can reuse the original session ID at the same socket.
    tmux.run(&["new-session", "-d", "-s", "original", "/bin/sleep 300"]);
    let replacement = open_target(&bridge.workspace());
    assert_eq!(replacement["sessionId"], original["sessionId"]);
    assert_ne!(replacement["generation"], original["generation"]);
    assert_rejected_without_changes(&bridge, &tmux, &original);
}

#[test]
fn pane_capture_checks_exact_membership_and_server_lifetime() {
    let tmux = Tmux::new();
    let setup = || {
        tmux.run(&[
            "new-session",
            "-d",
            "-s",
            "work",
            "-n",
            "focus",
            "/bin/sleep 300",
        ]);
        tmux.name_pane("work:focus", "focus");
        tmux.run(&[
            "new-window",
            "-d",
            "-t",
            "work:",
            "-n",
            "target",
            "/bin/sleep 300",
        ]);
        tmux.name_pane("work:target", "target");
    };
    setup();
    let bridge = Bridge::start(&tmux);
    let workspace = bridge.workspace();
    let mut exact = open_target(&workspace);
    exact["windowId"] =
        json!(tmux.run(&["display-message", "-p", "-t", "work:target", "#{window_id}"]));
    exact["paneId"] =
        json!(tmux.run(&["display-message", "-p", "-t", "work:target", "#{pane_id}"]));
    assert_eq!(bridge.read(&exact, "").0, 200);
    let target = pane_target(&workspace, "target");
    assert_eq!(target, exact);
    let focus = pane_target(&workspace, "focus");

    for (field, value) in [
        ("sessionId", json!("$99")),
        ("windowId", json!("@99")),
        ("windowId", focus["windowId"].clone()),
        ("paneId", json!("%99")),
        ("paneId", focus["paneId"].clone()),
    ] {
        let mut wrong = target.clone();
        wrong[field] = value;
        assert_eq!(
            bridge.read(&wrong, ""),
            (409, String::new()),
            "wrong {field}: {wrong}"
        );
    }

    let wid = target["windowId"].as_str().unwrap();
    let split = tmux.run(&[
        "split-window",
        "-d",
        "-P",
        "-F",
        "#{pane_id}",
        "-t",
        wid,
        "printf '%s\\n' split-screen-proof; exec /bin/sleep 300",
    ]);
    tmux.name_pane(&split, "target");
    tmux.wait_for_screen(&split, "split-screen-proof");
    let inventory = bridge.workspace();
    let siblings: Vec<_> = panes(&inventory)
        .iter()
        .filter(|pane| pane["windowId"] == wid)
        .collect();
    assert_eq!(siblings.len(), 2);
    let split_pane = siblings
        .iter()
        .find(|pane| pane["paneId"] == split)
        .unwrap();
    let sibling = target_for_pane(&inventory, split_pane);
    let (status, screen) = bridge.read(&target, "");
    assert_eq!(status, 200);
    assert!(!screen.contains("split-screen-proof"));
    let (status, screen) = bridge.read(&sibling, "");
    assert_eq!(status, 200);
    assert!(screen.contains("split-screen-proof"));
    let focus_wid = focus["windowId"].as_str().unwrap();
    tmux.run(&["join-pane", "-d", "-s", &split, "-t", focus_wid]);
    assert_eq!(bridge.read(&sibling, "").0, 409);
    tmux.run(&["join-pane", "-d", "-s", &split, "-t", wid]);
    // A replacement in the same window must not inherit the read identity.
    tmux.run(&["kill-pane", "-t", target["paneId"].as_str().unwrap()]);
    assert_eq!(bridge.read(&target, "").0, 409);
    let replacement_pane = pane_target(&bridge.workspace(), "target");
    assert_eq!(replacement_pane["paneId"], split);
    assert_eq!(bridge.read(&replacement_pane, "").0, 200);

    tmux.run(&["new-session", "-d", "-s", "other", "/bin/sleep 300"]);
    assert_eq!(bridge.workspace()["status"], "multiple_sessions");
    assert_eq!(bridge.read(&replacement_pane, "").0, 409);
    tmux.run(&["move-window", "-s", wid, "-t", "other:"]);
    tmux.run(&["kill-session", "-t", "work"]);
    assert_eq!(bridge.read(&replacement_pane, "").0, 409);
    let moved = pane_target(&bridge.workspace(), "target");
    assert_eq!(moved["windowId"], wid);
    assert_eq!(moved["paneId"], split);
    assert_eq!(bridge.read(&moved, "").0, 200);
    tmux.run(&["kill-window", "-t", wid]);
    assert_eq!(bridge.read(&moved, "").0, 409);

    tmux.run(&["kill-server"]);
    let deadline = Instant::now() + TIMEOUT;
    while tmux.server_is_running() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }
    assert_eq!(bridge.read(&target, "").0, 409);
    assert!(!tmux.server_is_running());
    setup();
    let new = pane_target(&bridge.workspace(), "target");
    for field in ["sessionId", "windowId", "paneId"] {
        assert_eq!(new[field], target[field]);
    }
    assert_ne!(new["generation"], target["generation"]);
    assert_eq!(bridge.read(&target, ""), (409, String::new()));
    assert_eq!(bridge.read(&new, "").0, 200);
}

#[test]
fn pane_capture_is_plain_visible_screen_only_and_does_not_change_focus_or_input() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    tmux.run(&[
        "new-window",
        "-d",
        "-t",
        "work:",
        "-n",
        "target",
        "/bin/sh",
        "-c",
        r#"i=0; while [ $i -lt 60 ]; do printf 'history-only\n'; i=$((i+1)); done
        printf '\033[2J\033[Hvisible line\n    indented line\n\033[31mcolored\033[0m\n'
        if IFS= read -r line; then printf '%s' "$line" > pane-input; fi
        exec /bin/sleep 300"#,
    ]);
    tmux.name_pane("work:target", "target");
    let bridge = Bridge::start(&tmux);
    let workspace = bridge.workspace();
    let target = pane_target(&workspace, "target");
    let pane = target["paneId"].as_str().unwrap();
    let focus = || {
        tmux.run(&[
            "display-message",
            "-p",
            "-t",
            "work:",
            "#{window_id}:#{pane_id}",
        ])
    };
    let before = focus();
    assert_eq!(
        before,
        format!(
            "{}:{}",
            panes(&workspace)[0]["windowId"].as_str().unwrap(),
            panes(&workspace)[0]["paneId"].as_str().unwrap()
        )
    );
    assert!(
        !before.ends_with(&format!(":{pane}")),
        "target must not have focus"
    );
    tmux.wait_for_screen(pane, "colored");
    tmux.run(&["send-keys", "-l", "-t", pane, "pending input"]);
    tmux.wait_for_screen(pane, "pending input");
    let text = target.to_string();
    let (status, headers, body) = bridge.raw_request(
        "POST",
        READ_PANE,
        &format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n",
            text.len()
        ),
        &text,
    );
    assert_eq!(status, 200);
    assert!(headers.contains("\r\ncontent-type: text/plain; charset=utf-8\r\n"));
    assert!(headers.contains("\r\ncache-control: no-store\r\n"));
    assert!(headers.contains("\r\nx-content-type-options: nosniff\r\n"));
    assert!(!headers.contains("access-control-"));
    assert!(body.contains("visible line\n    indented line\ncolored\npending input\n"));
    assert!(!body.contains("\x1b"));
    assert!(!body.contains("history-only"), "must exclude scrollback");
    assert!(!bridge.workspace().to_string().contains("indented line"));
    assert_eq!(focus(), before);
    assert!(
        !tmux.dir.join("pane-input").exists(),
        "read must not submit PC input"
    );
    tmux.run(&["send-keys", "-t", pane, "Enter"]);
    let deadline = Instant::now() + TIMEOUT;
    let input = loop {
        if let Ok(input) = fs::read_to_string(tmux.dir.join("pane-input"))
            && !input.is_empty()
        {
            break input;
        }
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    };
    assert_eq!(input, "pending input");
    let blank = pane_target(&workspace, "focus");
    let (status, screen) = bridge.read(&blank, "");
    assert_eq!(status, 200);
    assert!(screen.trim().is_empty());

    for headers in [
        "Origin: null\r\n",
        "Referer: http://browser.example/\r\n",
        "Sec-Fetch-Site: same-origin\r\n",
    ] {
        assert_eq!(bridge.read(&target, headers), (403, String::new()));
    }
    assert_eq!(bridge.request("GET", READ_PANE, "", "").0, 405);
    assert_eq!(bridge.request("OPTIONS", READ_PANE, "", "").0, 501);
    assert_eq!(
        bridge
            .request("POST", &format!("{READ_PANE}?target=bad"), "", "")
            .0,
        404
    );
    assert_eq!(
        bridge
            .request(
                "POST",
                READ_PANE,
                "Content-Type: text/plain\r\nContent-Length: 2\r\n",
                "{}"
            )
            .0,
        415
    );
    assert_eq!(
        bridge
            .request(
                "POST",
                READ_PANE,
                "Content-Type: application/json\r\nContent-Length: 257\r\n",
                &" ".repeat(257)
            )
            .0,
        413
    );
    let mut invalid = target;
    for pane in ["%01", "%1; display-message -p oops", "@1", "%4294967296"] {
        invalid["paneId"] = json!(pane);
        assert_eq!(bridge.read(&invalid, ""), (400, String::new()));
    }
}

#[test]
fn pane_read_cannot_trigger_configured_tmux_hooks() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    tmux.run(&[
        "new-window",
        "-d",
        "-t",
        "work:",
        "-n",
        "target",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:target", "target");
    let bridge = Bridge::start(&tmux);
    let target = pane_target(&bridge.workspace(), "target");
    let wid = target["windowId"].as_str().unwrap();
    let pane = target["paneId"].as_str().unwrap();
    let current = || tmux.run(&["display-message", "-p", "-t", "work:", "#{window_id}"]);
    let before = current();
    let change_focus = format!("select-window -t 'work:{wid}'");
    for options in [
        vec!["-g"],
        vec!["-t", "work"],
        vec!["-w", "-t", wid],
        vec!["-p", "-t", pane],
    ] {
        let hook = "after-capture-pane[77]";
        let mut set = vec!["set-hook"];
        set.extend(&options);
        set.extend([hook, &change_focus]);
        tmux.run(&set);
        assert_eq!(pane_named(&bridge.workspace(), "target")["eligible"], false);
        let (status, body) = bridge.read(&target, "");
        assert_eq!(current(), before, "pane read ran {hook} at {options:?}");
        assert_eq!(status, 409);
        assert!(body.is_empty());
        let mut unset = vec!["set-hook", "-u"];
        unset.extend(options);
        unset.push(hook);
        tmux.run(&unset);
    }
    assert_eq!(bridge.read(&target, "").0, 200);
}

#[test]
fn oversized_visible_capture_fails_without_partial_content_and_recovers() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-x",
        "300",
        "-y",
        "300",
        "-s",
        "work",
        "-n",
        "wide",
        "/bin/sh",
        "-c",
        r"i=0; while [ $i -lt 290 ]; do printf '%0290d\n' $i; i=$((i+1)); done
        printf 'screen-ready\n'; exec /bin/sleep 300",
    ]);
    tmux.name_pane("work:wide", "wide");
    let bridge = Bridge::start(&tmux);
    let target = pane_target(&bridge.workspace(), "wide");
    let pane = target["paneId"].as_str().unwrap();
    tmux.wait_for_screen(pane, "screen-ready");
    assert!(tmux.run(&["capture-pane", "-p", "-t", pane]).len() > 65536);
    assert_eq!(bridge.read(&target, ""), (503, String::new()));
    tmux.run(&["resize-window", "-t", "work:wide", "-x", "80", "-y", "24"]);
    let (status, body) = bridge.read(&target, "");
    assert_eq!(status, 200);
    assert!(body.len() <= 65536);
}

#[test]
fn optional_snapshot_metadata_leaves_exact_pane_ids_at_the_response_limit() {
    let tmux = Tmux::new();
    start_activity_session(&tmux);
    let name = "\"".repeat(2500);
    let create = ["new-window", "-d", "-t", "work:", "/bin/sleep 300"];
    let mut names = BTreeMap::from([("%0".to_owned(), "work".to_owned())]);
    for _ in 0..11 {
        names.insert(tmux.start_named_pane(&name, &create), name.clone());
    }
    let last = tmux.start_named_pane("z", &create);
    let bridge = Bridge::start_with_input(&tmux);
    let (_, body) = bridge.request("GET", SNAPSHOT, "", "");
    let mut minimal: Value = serde_json::from_str(&body).unwrap();
    // The bridge adds this flag after budgeting pane metadata.
    minimal
        .as_object_mut()
        .unwrap()
        .remove("openProjectEnabled");
    for pane in minimal["workspace"]["session"]["panes"]
        .as_array_mut()
        .unwrap()
    {
        let pane = pane.as_object_mut().unwrap();
        assert!(pane.remove("folder").is_some());
        pane.remove("mode");
        pane.remove("workingDirectory");
    }
    let last_name = "z".repeat(65536 - minimal.to_string().len() + 1);
    tmux.name_pane(&last, &last_name);
    names.insert(last, last_name);
    let lease = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
        + 60;
    tmux.run(&[
        "set-option",
        "-s",
        "@glowkin-pi-signals",
        &format!("{lease}|%0:busy|"),
    ]);
    tmux.run(&["set-option", "-s", "@glowkin-pi-topics", "|%0_Title|"]);

    let (status, body) = bridge.request("GET", SNAPSHOT, "", "");
    assert_eq!(status, 200);
    assert!(body.len() <= 65536);
    let snapshot: Value = serde_json::from_str(&body).unwrap();
    let workspace = &snapshot["workspace"];
    let listed: BTreeMap<_, _> = panes(workspace)
        .iter()
        .map(|pane| {
            (
                pane["paneId"].as_str().unwrap().to_owned(),
                pane["name"].as_str().unwrap().to_owned(),
            )
        })
        .collect();
    assert_eq!(listed, names);
    assert!(panes(workspace).iter().all(|p| p["paneId"].is_string()
        && p.get("folder").is_none()
        && p.get("activity").is_none()
        && p.get("topic").is_none()
        && p.get("workingDirectory").is_none()));
    assert_eq!(bridge.read(&pane_target(workspace, "work"), "").0, 200);
}

#[test]
fn stalled_tmux_capture_times_out_and_the_next_read_succeeds() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    let bridge = Bridge::start_with_tmux_wrapper(
        &tmux,
        &[],
        r#"#!/bin/sh
case "$*" in
    *"capture-pane -p"*) if [ ! -e stalled ]; then : > stalled; exec /bin/sleep 15; fi ;;
esac
PATH=${PATH#*:}; export PATH
exec tmux -S "$GLOWKIN_TEST_SOCKET" "$@"
"#,
    );
    let target = pane_target(&bridge.workspace(), "focus");
    assert_eq!(bridge.read(&target, ""), (503, String::new()));
    assert!(tmux.dir.join("stalled").exists());
    assert_eq!(bridge.read(&target, "").0, 200);
}

#[test]
fn pane_input_is_off_by_default() {
    let tmux = Tmux::new();
    tmux.start_reader(
        "target",
        &["new-session", "-d", "-s", "work", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start(&tmux);
    let target = pane_target(&bridge.workspace(), "target");
    assert_eq!(
        bridge.send_input(&target, json!({"text": "blocked"}), ""),
        (403, String::new())
    );
    tmux.assert_reader_received_only_probe(&target, "reader");
}

#[test]
fn terminal_input_preserves_literal_bytes_and_locks_during_pi_registration() {
    let tmux = Tmux::new();
    tmux.start_reader(
        "focus",
        &["new-session", "-d", "-s", "work", "-n", "focus"],
        "focus-reader",
    );
    tmux.start_reader(
        "target",
        &["new-window", "-d", "-t", "work:", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let workspace = bridge.workspace();
    assert_eq!(pane_named(&workspace, "target")["mode"], "terminal");
    let target = pane_target(&workspace, "target");
    let focused = pane_target(&workspace, "focus");
    let focus = || {
        tmux.run(&[
            "display-message",
            "-p",
            "-t",
            "work:",
            "#{window_id}:#{pane_id}",
        ])
    };
    let before = focus();
    assert_eq!(
        before,
        format!(
            "{}:{}",
            focused["windowId"].as_str().unwrap(),
            focused["paneId"].as_str().unwrap()
        )
    );

    let mut expected = Vec::new();
    for text in [
        "  Grüße 🙂 東京 ",
        ";",
        "-t",
        "--",
        r#"  '" \n \e \033 \; $HOME $(touch unexpected) `touch unexpected` #{pane_id} ;  "#,
    ] {
        assert_eq!(
            bridge.send_input(&target, json!({"text": text}), ""),
            (204, String::new()),
            "{text:?}"
        );
        expected.extend_from_slice(text.as_bytes());
    }
    tmux.assert_reader_bytes("reader", &expected);
    for (key, bytes) in [
        ("enter", b"\r".as_slice()),
        ("escape", b"\x1b"),
        ("up", b"\x1b[A"),
        ("down", b"\x1b[B"),
        ("left", b"\x1b[D"),
        ("right", b"\x1b[C"),
        ("backspace", b"\x7f"),
        ("ctrl-c", b"\x03"),
        ("ctrl-o", b"\x0f"),
    ] {
        assert_eq!(
            bridge.send_input(&target, json!({"key": key}), ""),
            (204, String::new()),
            "{key}"
        );
        expected.extend_from_slice(bytes);
        tmux.assert_reader_bytes("reader", &expected);
    }
    let pane = target["paneId"].as_str().unwrap();
    let marker = "0123456789abcdef0123456789abcdef";
    let terminal_header = "X-Glowkin-Terminal: 1\r\n";
    tmux.run(&[
        "set-option",
        "-p",
        "-t",
        pane,
        "@glowkin-chat",
        &format!("active:{marker}"),
    ]);
    for input in [
        json!({"text": "blocked"}),
        json!({"key": "enter"}),
        json!({"key": "ctrl-c"}),
        json!({"command": "blocked"}),
    ] {
        assert_eq!(bridge.send_input(&target, input, ""), (409, String::new()));
    }
    assert_eq!(bridge.read(&target, terminal_header), (423, String::new()));
    assert_eq!(bridge.read(&target, "").0, 200);
    tmux.run(&[
        "set-option",
        "-p",
        "-t",
        pane,
        "@glowkin-chat",
        &format!("exited:{marker}"),
    ]);
    let command = r#"  π -- ; #{pane_id} " $HOME ;  "#;
    assert_eq!(
        bridge.send_input(&target, json!({"command": command}), ""),
        (204, String::new())
    );
    expected.extend_from_slice(command.as_bytes());
    expected.push(b'\r');
    tmux.assert_reader_bytes("reader", &expected);
    assert_eq!(bridge.read(&target, terminal_header).0, 200);
    tmux.send_reader_probe(&target);
    expected.extend_from_slice(b"probe");
    tmux.assert_reader_bytes("reader", &expected);
    tmux.assert_reader_received_only_probe(&focused, "focus-reader");
    assert!(!tmux.dir.join("unexpected").exists());
    assert_eq!(focus(), before);
    let (status, screen) = bridge.read(&target, "");
    assert_eq!(status, 200);
    assert!(screen.contains("reader-ready"));
    assert!(!screen.contains("Grüße"), "the reader did not echo input");
}

#[test]
fn pane_input_enforces_payload_and_mutation_request_limits() {
    let tmux = Tmux::new();
    tmux.start_reader(
        "target",
        &["new-session", "-d", "-s", "work", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let target = pane_target(&bridge.workspace(), "target");
    for input in [
        json!(null),
        json!("enter"),
        json!({}),
        json!({"text": "", "key": "enter"}),
        json!({"text": "blocked", "extra": false}),
        json!({"text": 1}),
        json!({"text": ""}),
        json!({"text": "é".repeat(129)}),
        json!({"key": "Enter"}),
        json!({"key": "C-o"}),
        json!({"key": "tab"}),
    ] {
        assert_eq!(
            bridge.send_input(&target, input.clone(), ""),
            (400, String::new()),
            "{input}"
        );
    }
    for invalid in [
        '\0', '\n', '\r', '\t', '\x1b', '\x7f', '\u{85}', '\u{2028}', '\u{2029}',
    ] {
        assert_eq!(
            bridge.send_input(
                &target,
                json!({"text": format!("before{invalid}after")}),
                ""
            ),
            (400, String::new()),
            "{invalid:?}"
        );
    }
    let mut invalid_target = target.clone();
    invalid_target["paneId"] = json!("%01");
    assert_eq!(
        bridge
            .send_input(&invalid_target, json!({"key": "enter"}), "")
            .0,
        400
    );
    invalid_target = target.clone();
    invalid_target["extra"] = json!(false);
    assert_eq!(
        bridge
            .send_input(&invalid_target, json!({"key": "enter"}), "")
            .0,
        400
    );
    for header in [
        "Origin: null\r\n",
        "Referer: http://browser.example/\r\n",
        "Sec-Fetch-Mode: cors\r\n",
    ] {
        assert_eq!(
            bridge.send_input(&target, json!({"text": "blocked"}), header),
            (403, String::new())
        );
    }

    let send = |body: &str, headers: &str| bridge.request("POST", SEND_INPUT, headers, body);
    let fixed_length = |body: &str| {
        format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n",
            body.len()
        )
    };
    let mut request = target;
    request["input"] = json!({"text": "blocked"});
    let body = request.to_string();
    let length = body.len();
    for headers in [
        format!("Content-Length: {length}\r\n"),
        format!("Content-Type: application/json; charset=utf-8\r\nContent-Length: {length}\r\n"),
        format!("{}Content-Type: application/json\r\n", fixed_length(&body)),
    ] {
        assert_eq!(send(&body, &headers), (415, String::new()), "{headers:?}");
    }
    assert_eq!(
        send("", "Content-Type: application/json\r\n"),
        (400, String::new())
    );
    assert_eq!(
        send(
            &format!("{length:x}\r\n{body}\r\n0\r\n\r\n"),
            "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n"
        ),
        (400, String::new())
    );
    let duplicate = body.replace("\"text\":", "\"text\":\"duplicate\",\"text\":");
    assert_eq!(
        send(&duplicate, &fixed_length(&duplicate)),
        (400, String::new())
    );

    let max_text = "é".repeat(128);
    request["input"] = json!({"text": max_text});
    let body = request.to_string();
    let max_body = format!("{body}{}", " ".repeat(2048 - body.len()));
    let too_large = format!("{max_body} ");
    assert_eq!(
        send(&too_large, &fixed_length(&too_large)),
        (413, String::new())
    );
    assert_eq!(
        send(&max_body, &fixed_length(&max_body)),
        (204, String::new())
    );
    tmux.assert_reader_bytes("reader", max_text.as_bytes());
}

#[test]
fn pane_input_rejects_stale_and_ineligible_topology_without_retargeting() {
    let tmux = Tmux::new();
    let setup = |focus, target| {
        tmux.start_reader(
            "focus",
            &["new-session", "-d", "-s", "work", "-n", "focus"],
            focus,
        );
        tmux.start_reader(
            "target",
            &["new-window", "-d", "-t", "work:", "-n", "target"],
            target,
        );
    };
    setup("focus-reader", "original-reader");
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let workspace = bridge.workspace();
    let target = pane_target(&workspace, "target");
    let focus = pane_target(&workspace, "focus");
    let reject = |target: &Value, scenario: &str| {
        assert_eq!(
            bridge.send_input(target, json!({"text": "blocked"}), ""),
            (409, String::new()),
            "{scenario}: {target}"
        );
    };
    for (field, value) in [
        ("sessionId", json!("$99")),
        ("windowId", json!("@99")),
        ("windowId", focus["windowId"].clone()),
        ("paneId", json!("%99")),
        ("paneId", focus["paneId"].clone()),
    ] {
        let mut wrong = target.clone();
        wrong[field] = value;
        reject(&wrong, field);
    }

    let wid = target["windowId"].as_str().unwrap();
    let split = tmux.start_reader(
        "target",
        &["split-window", "-d", "-t", wid],
        "replacement-reader",
    );
    let mut sibling = target.clone();
    sibling["paneId"] = json!(split);
    for (destination, reader, text) in [
        (&target, "original-reader", "original only"),
        (&sibling, "replacement-reader", "replacement only"),
    ] {
        assert_eq!(
            bridge.send_input(destination, json!({"text": text}), "").0,
            204
        );
        tmux.assert_reader_bytes(reader, text.as_bytes());
    }
    tmux.run(&["set-option", "-w", "-t", wid, "synchronize-panes", "on"]);
    reject(&target, "synchronized panes");
    reject(&sibling, "synchronized panes");
    tmux.run(&["set-option", "-w", "-t", wid, "synchronize-panes", "off"]);
    tmux.send_reader_probe(&target);
    tmux.send_reader_probe(&sibling);
    tmux.assert_reader_bytes("original-reader", b"original onlyprobe");
    tmux.assert_reader_bytes("replacement-reader", b"replacement onlyprobe");
    tmux.assert_reader_received_only_probe(&focus, "focus-reader");
    tmux.run(&["kill-pane", "-t", target["paneId"].as_str().unwrap()]);
    reject(&target, "replaced pane in the same window");
    let replacement = pane_target(&bridge.workspace(), "target");
    assert_eq!(replacement["paneId"], split);

    tmux.start_reader(
        "other",
        &["new-session", "-d", "-s", "other", "-n", "other"],
        "other-reader",
    );
    reject(&replacement, "multiple sessions");
    tmux.run(&["move-window", "-s", wid, "-t", "other:"]);
    tmux.run(&["kill-session", "-t", "work"]);
    reject(&replacement, "pane moved to another session");
    let workspace = bridge.workspace();
    let moved = pane_target(&workspace, "target");
    assert_eq!(moved["paneId"], split);
    assert_ne!(moved["sessionId"], replacement["sessionId"]);
    tmux.send_reader_probe(&moved);
    tmux.assert_reader_bytes("replacement-reader", b"replacement onlyprobeprobe");
    tmux.assert_reader_received_only_probe(&pane_target(&workspace, "other"), "other-reader");
    tmux.run(&["kill-window", "-t", wid]);
    reject(&moved, "window gone");

    tmux.run(&["kill-server"]);
    let deadline = Instant::now() + TIMEOUT;
    while tmux.server_is_running() {
        assert!(
            Instant::now() < deadline,
            "private tmux server did not stop"
        );
        thread::sleep(Duration::from_millis(10));
    }
    reject(&target, "server gone");
    assert!(!tmux.server_is_running(), "POST started a tmux server");
    setup("new-focus-reader", "new-target-reader");
    let workspace = bridge.workspace();
    let restarted = pane_target(&workspace, "target");
    for field in ["sessionId", "windowId", "paneId"] {
        assert_eq!(restarted[field], target[field]);
    }
    assert_ne!(restarted["generation"], target["generation"]);
    reject(&target, "reused IDs on a new server");
    tmux.assert_reader_received_only_probe(&restarted, "new-target-reader");
    tmux.assert_reader_received_only_probe(&pane_target(&workspace, "focus"), "new-focus-reader");
}

#[test]
fn pane_input_rejects_input_disabled_modal_and_dead_panes() {
    let tmux = Tmux::new();
    tmux.start_reader(
        "focus",
        &["new-session", "-d", "-s", "work", "-n", "focus"],
        "focus-reader",
    );
    let pane = tmux.start_reader(
        "target",
        &["new-window", "-d", "-t", "work:", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let workspace = bridge.workspace();
    let target = pane_target(&workspace, "target");
    let reject = |input: Value, scenario: &str| {
        assert_eq!(
            bridge.send_input(&target, input, ""),
            (409, String::new()),
            "{scenario}"
        );
    };
    let state = |format| tmux.run(&["display-message", "-p", "-t", &pane, format]);

    tmux.run(&["select-pane", "-d", "-t", &pane]);
    assert_eq!(state("#{pane_input_off}"), "1");
    reject(json!({"text": "blocked"}), "input disabled");
    assert_eq!(state("#{pane_input_off}"), "1");
    tmux.run(&["select-pane", "-e", "-t", &pane]);

    tmux.run(&["copy-mode", "-t", &pane]);
    assert_eq!(state("#{pane_in_mode}"), "1");
    reject(json!({"key": "escape"}), "copy mode");
    assert_eq!(state("#{pane_in_mode}"), "1", "POST drove tmux UI");
    tmux.run(&["send-keys", "-X", "-t", &pane, "cancel"]);
    tmux.assert_reader_received_only_probe(&target, "reader");

    tmux.run(&["set-option", "-p", "-t", &pane, "remain-on-exit", "on"]);
    tmux.run(&["respawn-pane", "-k", "-t", &pane, "/bin/false"]);
    let deadline = Instant::now() + TIMEOUT;
    while state("#{pane_dead}") != "1" {
        assert!(Instant::now() < deadline, "pane did not exit");
        thread::sleep(Duration::from_millis(10));
    }
    let before = tmux.panes();
    assert!(
        pane_named(&bridge.workspace(), "target")
            .get("folder")
            .is_none()
    );
    reject(json!({"text": "blocked"}), "dead pane");
    assert_eq!(tmux.panes(), before);
    tmux.assert_reader_received_only_probe(&pane_target(&workspace, "focus"), "focus-reader");
}

#[test]
fn pane_input_cannot_trigger_configured_send_keys_hooks() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    let pane = tmux.start_reader(
        "target",
        &["new-window", "-d", "-t", "work:", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let target = pane_target(&bridge.workspace(), "target");
    let wid = target["windowId"].as_str().unwrap();
    let focus = || tmux.run(&["display-message", "-p", "-t", "work:", "#{window_name}"]);
    assert_eq!(focus(), "focus");
    let change_focus = format!("select-window -t 'work:{wid}'");
    for options in [
        vec!["-g"],
        vec!["-t", "work"],
        vec!["-w", "-t", wid],
        vec!["-p", "-t", &pane],
    ] {
        let hook = "after-send-keys[77]";
        let mut set = vec!["set-hook"];
        set.extend(&options);
        set.extend([hook, &change_focus]);
        tmux.run(&set);
        let response = bridge.send_input(&target, json!({"key": "enter"}), "");
        assert_eq!(focus(), "focus", "POST ran {hook} at {options:?}");
        assert_eq!(response, (409, String::new()), "{options:?}");
        let mut unset = vec!["set-hook", "-u"];
        unset.extend(options);
        unset.push(hook);
        tmux.run(&unset);
    }
    tmux.assert_reader_received_only_probe(&target, "reader");
}

#[test]
fn pane_input_ignores_the_attached_read_only_tmux_client() {
    let tmux = Tmux::new();
    tmux.run(&[
        "new-session",
        "-d",
        "-s",
        "work",
        "-n",
        "focus",
        "/bin/sleep 300",
    ]);
    tmux.name_pane("work:focus", "focus");
    tmux.start_reader(
        "target",
        &["new-window", "-d", "-t", "work:", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_input_args(&tmux, &[ENABLE_TERMINAL_INPUT]);
    let target = pane_target(&bridge.workspace(), "target");
    // Control mode provides an attached client without requiring a test-side PTY.
    let mut client = tmux
        .tmux()
        .args(["-C", "attach-session", "-r", "-t", "work"])
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .spawn()
        .unwrap();
    let deadline = Instant::now() + TIMEOUT;
    while tmux.run(&["list-clients", "-F", "#{client_readonly}"]) != "1" {
        assert!(
            Instant::now() < deadline,
            "read-only tmux client did not attach"
        );
        thread::sleep(Duration::from_millis(10));
    }
    let hooks = ["command-error", "after-display-message"];
    for hook in hooks {
        tmux.run(&[
            "set-hook",
            "-g",
            hook,
            &format!("set-option -g @{hook} hit"),
        ]);
    }

    let text = "-β🙂;";
    let text_response = bridge.send_input(&target, json!({"text": text}), "");
    let key_response = bridge.send_input(&target, json!({"key": "enter"}), "");
    // Closing control stdin detaches the client after both requests have completed.
    assert!(client.wait().unwrap().success());
    for hook in hooks {
        assert_eq!(
            tmux.run(&["show-options", "-gqv", &format!("@{hook}")]),
            "",
            "POST ran {hook}"
        );
    }
    assert_eq!(text_response, (204, String::new()));
    assert_eq!(key_response, (204, String::new()));
    tmux.assert_reader_bytes("reader", format!("{text}\r").as_bytes());
    assert_eq!(
        tmux.run(&[
            "list-windows",
            "-t",
            "work",
            "-f",
            "#{window_active}",
            "-F",
            "#{window_name}"
        ]),
        "focus"
    );
}

#[test]
fn pane_input_deadline_is_uncertain_without_replaying_a_delivered_write() {
    let tmux = Tmux::new();
    tmux.start_reader(
        "target",
        &["new-session", "-d", "-s", "work", "-n", "target"],
        "reader",
    );
    let bridge = Bridge::start_with_tmux_wrapper(
        &tmux,
        &[ENABLE_TERMINAL_INPUT],
        r#"#!/bin/sh
PATH=${PATH#*:}; export PATH
case "$*" in
    *"source-file -")
        if [ ! -e input-attempts ]; then
            echo first >> input-attempts
            tmux -S "$GLOWKIN_TEST_SOCKET" "$@" >/dev/null || exit $?
            : > delivered
            exec /bin/sleep 15
        fi
        echo next >> input-attempts
        ;;
esac
exec tmux -S "$GLOWKIN_TEST_SOCKET" "$@"
"#,
    );
    let target = pane_target(&bridge.workspace(), "target");
    assert_eq!(
        bridge.send_input(&target, json!({"text": "first"}), ""),
        (503, String::new())
    );
    assert!(
        tmux.dir.join("delivered").exists(),
        "wrapper did not complete the tmux command"
    );
    tmux.assert_reader_bytes("reader", b"first");
    assert_eq!(bridge.read(&target, "").0, 200);
    let attempts = || fs::read_to_string(tmux.dir.join("input-attempts")).unwrap();
    assert_eq!(
        attempts(),
        "first\n",
        "bridge retried an uncertain mutation"
    );

    // This is a fresh action after reconciliation, not a replay of the uncertain input.
    assert_eq!(
        bridge.send_input(&target, json!({"text": "next"}), ""),
        (204, String::new())
    );
    tmux.assert_reader_bytes("reader", b"firstnext");
    assert_eq!(attempts(), "first\nnext\n");
}

fn panes(workspace: &Value) -> &[Value] {
    workspace["session"]["panes"]
        .as_array()
        .expect("ready workspace panes")
}

fn pane_named<'a>(workspace: &'a Value, name: &str) -> &'a Value {
    panes(workspace)
        .iter()
        .find(|pane| pane["name"] == name)
        .expect("listed pane")
}

fn pane_target(workspace: &Value, name: &str) -> Value {
    target_for_pane(workspace, pane_named(workspace, name))
}

fn target_for_pane(workspace: &Value, pane: &Value) -> Value {
    let mut target = open_target(workspace);
    target["windowId"] = json!(pane["windowId"].as_str().unwrap());
    target["paneId"] = json!(pane["paneId"].as_str().unwrap());
    target
}

fn assert_rejected_without_changes(bridge: &Bridge, tmux: &Tmux, target: &Value) {
    let before = tmux.panes();
    assert_eq!(bridge.open(target, None), 409, "target: {target}");
    assert_eq!(tmux.panes(), before, "rejected POST changed tmux panes");
}

fn open_target(workspace: &Value) -> Value {
    assert_eq!(workspace["status"], "ready", "{workspace}");
    let session = &workspace["session"];
    let id = session["id"].as_str().expect("ready workspace session ID");
    let generation = session["generation"]
        .as_str()
        .expect("ready workspace generation");
    assert!(!generation.is_empty(), "empty generation: {workspace}");
    json!({"sessionId": id, "generation": generation})
}

fn ready_windows(workspace: &Value) -> BTreeMap<String, String> {
    open_target(workspace);
    panes(workspace)
        .iter()
        .map(|pane| {
            (
                pane["windowId"].as_str().unwrap().to_owned(),
                pane["name"].as_str().unwrap().to_owned(),
            )
        })
        .collect()
}

struct Tmux {
    dir: PathBuf,
    socket: PathBuf,
}

impl Tmux {
    fn new() -> Self {
        // /tmp keeps the Unix socket path short.
        let output = Command::new("mktemp")
            .arg("-d")
            .env("TMPDIR", "/tmp")
            .output()
            .unwrap();
        assert!(output.status.success());
        let dir = PathBuf::from(String::from_utf8(output.stdout).unwrap().trim_end());
        fs::create_dir(dir.join("home")).unwrap();
        Self {
            socket: dir.join("socket"),
            dir,
        }
    }

    fn command(&self, program: &str) -> Command {
        let mut command = Command::new(program);
        command
            .current_dir(&self.dir)
            .env("HOME", self.dir.join("home"))
            .env("XDG_CONFIG_HOME", self.dir.join("home"))
            .env("SHELL", "/bin/sh")
            .env_remove("ENV")
            .env_remove("BASH_ENV")
            .env_remove("TMUX")
            .env_remove("TMUX_PANE");
        command
    }

    fn tmux(&self) -> Command {
        let mut command = self.command("tmux");
        // Setup, probes, and teardown always select this test's private socket.
        command
            .arg("-S")
            .arg(&self.socket)
            .args(["-f", "/dev/null"]);
        command
    }

    fn run(&self, args: &[&str]) -> String {
        let output = self.tmux().args(args).output().unwrap();
        assert!(
            output.status.success(),
            "tmux {args:?}: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        String::from_utf8(output.stdout)
            .unwrap()
            .trim_end_matches('\n')
            .to_owned()
    }

    fn name_pane(&self, pane: &str, name: &str) {
        self.run(&["set-option", "-p", "-t", pane, "@glowkin-name", name]);
    }

    fn start_named_pane(&self, name: &str, args: &[&str]) -> String {
        let (command, args) = args.split_first().unwrap();
        let mut create = vec![*command, "-P", "-F", "#{pane_id}"];
        create.extend_from_slice(args);
        let pane = self.run(&create);
        self.name_pane(&pane, name);
        pane
    }

    fn new_window_at(&self, name: &str, path: &std::path::Path) {
        // A literal argv path bypasses tmux's format expansion on -c.
        let output = self
            .tmux()
            .args([
                "new-window",
                "-dP",
                "-F",
                "#{pane_id}",
                "-t",
                "work:",
                "-n",
                name,
                "/bin/sh",
                "-c",
                "cd -- \"$1\" && exec /bin/sleep 300",
                "glowkin-folder",
            ])
            .arg(path)
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        let pane = std::str::from_utf8(&output.stdout).unwrap().trim_end();
        self.name_pane(pane, name);
        let deadline = Instant::now() + TIMEOUT;
        loop {
            let output = self
                .tmux()
                .args(["display-message", "-p", "-t", pane, "#{pane_current_path}"])
                .output()
                .unwrap();
            assert!(output.status.success());
            if output.stdout.strip_suffix(b"\n") == Some(path.as_os_str().as_bytes()) {
                break;
            }
            assert!(
                Instant::now() < deadline,
                "unexpected cwd {:?}",
                output.stdout
            );
            thread::sleep(Duration::from_millis(10));
        }
    }

    fn start_reader(&self, name: &str, args: &[&str], output: &str) -> String {
        let mut args = args.to_vec();
        args.extend([
            "-c",
            self.dir.to_str().unwrap(),
            "/bin/sh",
            "-c",
            r#"stty raw -echo && printf 'reader-ready\n' && exec /bin/cat > "$1""#,
            "glowkin-reader",
            output,
        ]);
        let pane = self.start_named_pane(name, &args);
        self.wait_for_screen(&pane, "reader-ready");
        pane
    }

    fn assert_reader_bytes(&self, output: &str, expected: &[u8]) {
        let deadline = Instant::now() + TIMEOUT;
        loop {
            let bytes = fs::read(self.dir.join(output)).unwrap_or_default();
            assert!(
                expected.starts_with(&bytes),
                "{output}: expected {expected:?}, received {bytes:?}"
            );
            if bytes == expected {
                return;
            }
            assert!(
                Instant::now() < deadline,
                "{output}: expected {expected:?}, received {bytes:?}"
            );
            thread::sleep(Duration::from_millis(10));
        }
    }

    fn assert_reader_received_only_probe(&self, target: &Value, output: &str) {
        // A direct write proves the reader is live and follows any earlier pane input in order.
        self.send_reader_probe(target);
        self.assert_reader_bytes(output, b"probe");
    }

    fn send_reader_probe(&self, target: &Value) {
        let pane = target["paneId"].as_str().unwrap();
        self.run(&["send-keys", "-l", "-t", pane, "probe"]);
    }

    fn wait_for_screen(&self, pane: &str, marker: &str) {
        let deadline = Instant::now() + TIMEOUT;
        while !self
            .run(&["capture-pane", "-p", "-t", pane])
            .contains(marker)
        {
            assert!(Instant::now() < deadline, "pane did not paint {marker}");
            thread::sleep(Duration::from_millis(10));
        }
    }

    fn server_is_running(&self) -> bool {
        self.tmux()
            .arg("list-sessions")
            .output()
            .unwrap()
            .status
            .success()
    }

    fn windows(&self) -> BTreeMap<String, String> {
        self.run(&["list-windows", "-a", "-F", "#{window_id}\t#{window_name}"])
            .lines()
            .map(|line| {
                let (id, name) = line.split_once('\t').unwrap();
                (id.to_owned(), name.to_owned())
            })
            .collect()
    }

    fn panes(&self) -> String {
        self.run(&[
            "list-panes",
            "-a",
            "-F",
            "#{session_id}:#{window_id}:#{pane_id} pid=#{pane_pid} dead=#{pane_dead}",
        ])
    }
}

impl Drop for Tmux {
    fn drop(&mut self) {
        let _ = self.tmux().arg("kill-server").output();
        let _ = fs::remove_dir_all(&self.dir);
    }
}

struct Bridge {
    child: Child,
    address: SocketAddr,
}

impl Bridge {
    fn start(tmux: &Tmux) -> Self {
        Self::start_with_input_args(tmux, &[])
    }

    fn start_with_input(tmux: &Tmux) -> Self {
        Self::start_with_input_args(tmux, &[ENABLE_PANE_INPUT])
    }

    fn start_with_input_args(tmux: &Tmux, args: &[&str]) -> Self {
        let mut command = tmux.command(env!("CARGO_BIN_EXE_glowkin-bridge"));
        command.args(args).arg("--tmux-socket").arg(&tmux.socket);
        Self::start_command(command)
    }

    fn start_with_tmux_wrapper(tmux: &Tmux, args: &[&str], script: &str) -> Self {
        let wrapper = tmux.dir.join("tmux");
        fs::write(&wrapper, script).unwrap();
        fs::set_permissions(&wrapper, fs::Permissions::from_mode(0o700)).unwrap();
        let path = std::env::join_paths(
            std::iter::once(tmux.dir.clone())
                .chain(std::env::split_paths(&std::env::var_os("PATH").unwrap())),
        )
        .unwrap();
        let mut command = tmux.command(env!("CARGO_BIN_EXE_glowkin-bridge"));
        command
            .args(args)
            .env("PATH", path)
            .env("GLOWKIN_TEST_SOCKET", &tmux.socket);
        Self::start_command(command)
    }

    fn start_command(mut command: Command) -> Self {
        let reservation = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = reservation.local_addr().unwrap();
        drop(reservation);
        let child = command
            .args(["--port", &address.port().to_string()])
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let mut bridge = Self { child, address };
        let mut stdout = BufReader::new(bridge.child.stdout.take().unwrap());
        let (ready, started) = mpsc::channel();
        thread::spawn(move || {
            let mut line = String::new();
            let _ = ready.send(stdout.read_line(&mut line).map(|_| line));
        });
        assert_eq!(
            started.recv_timeout(TIMEOUT).unwrap().unwrap().trim(),
            format!("Bridge listening on {address}")
        );
        bridge
    }

    fn stop(&mut self) {
        assert!(
            Command::new("kill")
                .args(["-INT", &self.child.id().to_string()])
                .status()
                .unwrap()
                .success()
        );
        let deadline = Instant::now() + TIMEOUT;
        loop {
            if let Some(status) = self.child.try_wait().unwrap() {
                assert!(status.success(), "bridge exited with {status}");
                return;
            }
            assert!(Instant::now() < deadline, "bridge did not stop on SIGINT");
            thread::sleep(Duration::from_millis(10));
        }
    }

    fn snapshot(&self) -> Value {
        let (status, body) = self.request("GET", SNAPSHOT, "", "");
        assert_eq!(status, 200, "{body}");
        serde_json::from_str(&body).unwrap()
    }

    fn workspace(&self) -> Value {
        let snapshot = self.snapshot();
        assert!(
            snapshot["workspace"].is_object(),
            "GET snapshot lacks a workspace object: {snapshot}"
        );
        snapshot["workspace"].clone()
    }

    fn open(&self, target: &Value, origin: Option<&str>) -> u16 {
        let body = target.to_string();
        let mut headers = format!(
            "Content-Type: application/json\r\nContent-Length: {}\r\n",
            body.len()
        );
        if let Some(origin) = origin {
            headers.push_str(&format!("Origin: {origin}\r\n"));
        }
        self.request("POST", OPEN_SHELL, &headers, &body).0
    }

    fn read(&self, target: &Value, headers: &str) -> (u16, String) {
        let body = target.to_string();
        self.request(
            "POST",
            READ_PANE,
            &format!(
                "Content-Type: application/json\r\nContent-Length: {}\r\n{headers}",
                body.len()
            ),
            &body,
        )
    }

    fn send_input(&self, target: &Value, input: Value, headers: &str) -> (u16, String) {
        let mut body = target.clone();
        body["input"] = input;
        let body = body.to_string();
        self.request(
            "POST",
            SEND_INPUT,
            &format!(
                "Content-Type: application/json\r\nContent-Length: {}\r\n{headers}",
                body.len()
            ),
            &body,
        )
    }

    fn post_json(&self, path: &str, body: &Value) -> (u16, String, String) {
        let body = body.to_string();
        self.raw_request(
            "POST",
            path,
            &format!(
                "Content-Type: application/json\r\nContent-Length: {}\r\n",
                body.len()
            ),
            &body,
        )
    }

    fn request(&self, method: &str, path: &str, headers: &str, body: &str) -> (u16, String) {
        let (status, _, body) = self.raw_request(method, path, headers, body);
        (status, body)
    }

    fn raw_request(
        &self,
        method: &str,
        path: &str,
        headers: &str,
        body: &str,
    ) -> (u16, String, String) {
        let mut stream = self.connect_request(method, path, headers, body);
        let mut response = String::new();
        stream.read_to_string(&mut response).unwrap();
        let (head, body) = response
            .split_once("\r\n\r\n")
            .unwrap_or_else(|| panic!("invalid response to {method} {path}: {response:?}"));
        (
            head.split_whitespace().nth(1).unwrap().parse().unwrap(),
            format!("{head}\r\n"),
            body.to_owned(),
        )
    }

    fn connect_request(&self, method: &str, path: &str, headers: &str, body: &str) -> TcpStream {
        let address = self.address;
        let mut stream = TcpStream::connect_timeout(&address, TIMEOUT).unwrap();
        stream.set_read_timeout(Some(TIMEOUT)).unwrap();
        stream.set_write_timeout(Some(TIMEOUT)).unwrap();
        write!(stream, "{method} {path} HTTP/1.1\r\nHost: {address}\r\nConnection: close\r\n{headers}\r\n{body}").unwrap();
        stream
    }
}

impl Drop for Bridge {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
