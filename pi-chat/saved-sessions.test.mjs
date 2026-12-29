import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

const adapter = readFileSync(new URL("./saved-sessions.mjs", import.meta.url), "utf8");

test("host adapter lists Pi sessions without a pane and exports only bounded metadata", (t) => {
  const agentDir = mkdtempSync(join(tmpdir(), "glowkin-saved-sessions-"));
  t.after(() => rmSync(agentDir, { recursive: true, force: true }));
  const env = { ...process.env, PI_CODING_AGENT_DIR: agentDir };
  delete env.TMUX;
  delete env.TMUX_PANE;
  const discover = () => JSON.parse(execFileSync(process.execPath, ["--input-type=module", "-e", adapter],
    { env, encoding: "utf8", timeout: 10_000 }));
  assert.deepEqual(discover(), []);

  const sessions = join(agentDir, "sessions", "test-project");
  mkdirSync(sessions, { recursive: true });
  const cwd = join(agentDir, "unmounted-project"); // Rust must distinguish a missing folder on resume.
  const file = join(sessions, "test.jsonl");
  const id = "fixture-session";
  const timestamp = "2025-01-02T03:04:05.000Z";
  writeFileSync(file, [
    { type: "session", version: 3, id, timestamp, cwd },
    { type: "session_info", id: "name", parentId: null, timestamp, name: "Project\nnotes" },
    { type: "message", id: "msg", parentId: "name", timestamp,
      message: { role: "user", timestamp: Date.parse(timestamp), content: "Hello\n" + "🙂".repeat(100) } },
  ].map((entry) => JSON.stringify(entry)).join("\n") + "\n");
  writeFileSync(join(sessions, "invalid.jsonl"), JSON.stringify({ type: "session", version: 3, id: "invalid", timestamp, cwd: "relative" }));
  assert.deepEqual(discover(), [{
    id, file, cwd, name: "Project notes", preview: "Hello " + "🙂".repeat(62), lastActivity: timestamp,
  }]);

  const promptFile = join(sessions, "prompt.jsonl");
  const promptTimestamp = "2025-01-02T03:04:06.000Z";
  writeFileSync(promptFile, [
    { type: "session", version: 3, id: "prompt-session", timestamp: promptTimestamp, cwd },
    { type: "message", id: "msg", parentId: null, timestamp: promptTimestamp,
      message: { role: "user", timestamp: Date.parse(promptTimestamp), content: "Plan\n\t" + "🙂".repeat(70) } },
  ].map((entry) => JSON.stringify(entry)).join("\n") + "\n");
  const emptyFile = join(sessions, "empty.jsonl");
  const emptyTimestamp = "2025-01-02T03:04:07.000Z";
  writeFileSync(emptyFile, JSON.stringify({ type: "session", version: 3, id: "empty-session", timestamp: emptyTimestamp, cwd }) + "\n");

  const rows = new Map(discover().map((row) => [row.id, row]));
  assert.deepEqual(rows.get("prompt-session"), {
    id: "prompt-session", file: promptFile, cwd,
    name: "Plan " + "🙂".repeat(18), preview: "Plan " + "🙂".repeat(62), lastActivity: promptTimestamp,
  });
  assert.deepEqual(rows.get("empty-session"), {
    id: "empty-session", file: emptyFile, cwd, name: "Untitled chat", preview: "(no messages)", lastActivity: emptyTimestamp,
  });
});
