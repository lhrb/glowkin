import { strict as assert } from "node:assert";
import { mkdtemp, rm, stat } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { once } from "node:events";
import { setTimeout as delay } from "node:timers/promises";
import { test } from "node:test";
import { createChat, nonce, parseRequest, REQUEST_LIMIT, RESPONSE_LIMIT, supportsDraft, toMessage, type Activity, type Message } from "./chat.ts";
import { isForegroundProcStat, parsePaneList } from "./pane.ts";
import { activeEndpointGone, openEndpoint } from "./socket.ts";

const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3" };
const instanceId = "a".repeat(32);
const request = { ...target, instanceId, op: "read" as const };

function fixture() {
  let draft: string | null = "PC draft";
  let activity: Activity = "idle";
  let writes = 0;
  let queued = false;
  let onSend: () => void = () => {};
  const sent: string[] = [];
  let messages: Message[] = [];
  const chat = createChat(instanceId, target, {
    getDraft: () => draft,
    setDraft: (text) => { draft = text; writes++; },
    send: (text) => { sent.push(text); onSend(); },
    activity: () => activity,
    queued: () => queued,
    history: () => messages,
    subagents: () => ({ running: null }),
  });
  const read = (includeSend?: true) => {
    const reply = chat.handle({ ...request, includeSend });
    assert.ok(reply.status === "ok" && "messages" in reply);
    return reply;
  };
  return {
    chat, read,
    edit: (draftRevision: string, text = "phone draft") => chat.handle({ ...request, op: "edit", text, draftRevision }),
    send: (draftRevision: string, text = "PC draft") => chat.handle({ ...request, op: "send", text, draftRevision }),
    onSend: (value: () => void) => { onSend = value; },
    setQueued: (value: boolean) => { queued = value; },
    sent,
    setDraft: (value: string | null) => { draft = value; },
    setActivity: (value: Activity) => { activity = value; chat.invalidate(); },
    setMessages: (value: Message[]) => { messages = value; },
    writes: () => writes,
  };
}

test("PC wins text changes and typing followed by undo; successful revisions cannot be replayed", () => {
  const f = fixture();
  const initial = f.read().draftRevision;
  f.setDraft("newer PC draft");
  assert.deepEqual(f.edit(initial), { status: "conflict" });
  const previous = f.read().draftRevision;
  f.chat.invalidate();
  assert.deepEqual(f.edit(previous), { status: "conflict" });
  const fresh = f.read().draftRevision;
  assert.deepEqual(f.edit(fresh), { status: "ok" });
  assert.deepEqual(f.edit(fresh), { status: "conflict" });
  assert.equal(f.read().draft, "phone draft");
  assert.equal(f.writes(), 1);
});

test("blocks during prompts/compaction and requires a fresh revision afterward", () => {
  const f = fixture();
  const initial = f.read().draftRevision;
  f.setQueued(true);
  for (const activity of ["respond_on_pc", "compacting"] as const) {
    f.setActivity(activity);
    const snapshot = f.read();
    assert.equal(snapshot.activity, activity);
    assert.equal(snapshot.queued, true);
    assert.deepEqual(f.edit(snapshot.draftRevision), { status: "blocked" });
  }
  f.setActivity("working");
  assert.deepEqual(f.edit(initial), { status: "conflict" });
  assert.equal(f.writes(), 0);
});

test("exact target binding and unavailable draft", () => {
  const f = fixture();
  const snapshot = f.read();
  for (const change of [{ sessionId: "$5" }, { generation: "123-457" }, { windowId: "@5" }, { paneId: "%5" }, { instanceId: nonce() }]) {
    assert.deepEqual(f.chat.handle({ ...request, op: "edit", ...change, text: "bad", draftRevision: snapshot.draftRevision }),
      { status: "unavailable" });
  }
  for (const draft of [null, "😀".repeat(4097), "\x1b"]) {
    f.setDraft(draft);
    const current = f.read();
    assert.equal(current.draft, null);
    assert.deepEqual(f.edit(current.draftRevision), { status: "blocked" });
  }
  assert.equal(f.writes(), 0);
});

test("draft and framing limits use UTF-8 bytes and reject invalid controls", () => {
  const payload = { ...request, op: "edit", draftRevision: nonce(), text: "hello\t\n😀" };
  assert.deepEqual(parseRequest(Buffer.from(JSON.stringify(payload))), payload);
  assert.equal(parseRequest(Buffer.alloc(REQUEST_LIMIT)), undefined);
  assert.equal(parseRequest(Buffer.from([0xc3])), undefined);
  const send = { ...payload, op: "send" };
  assert.deepEqual(parseRequest(Buffer.from(JSON.stringify(send))), send);
  assert.equal(parseRequest(Buffer.from(JSON.stringify({ ...send, draftRevision: "bad" }))), undefined);
  const extendedRead = { ...request, includeSend: true };
  assert.deepEqual(parseRequest(Buffer.from(JSON.stringify(extendedRead))), extendedRead);
  assert.ok(supportsDraft("😀".repeat(4096)));
  assert.ok(!supportsDraft("😀".repeat(4096) + "a"));
  for (const char of ["\u0000", "\r", "\u0085", "\u2028", "\u2029", "\ud800"]) {
    assert.ok(!supportsDraft(char));
  }
});

test("sends exact literal draft and consumes its revision synchronously while Pi still reports idle", () => {
  const f = fixture();
  const text = "  /skill:fixture\nπ\t ";
  f.setDraft(text);
  const { draftRevision } = f.read();
  assert.deepEqual(f.send(draftRevision, text.trim()), { status: "conflict" });
  f.onSend(() => assert.deepEqual(f.send(draftRevision, text), { status: "conflict" }));
  assert.deepEqual(f.send(draftRevision, text), { status: "ok" });
  assert.deepEqual(f.send(draftRevision, text), { status: "conflict" });
  assert.deepEqual(f.sent, [text]);
  assert.equal(f.read().draft, "");
  assert.equal(f.writes(), 1);
});

test("definitely rejects busy, blocked, queued, stale, blank or mismatched sends", () => {
  const f = fixture();
  const snapshot = f.read();
  for (const change of [{ sessionId: "$5" }, { generation: "123-457" }, { windowId: "@5" }, { paneId: "%5" }, { instanceId: nonce() }]) {
    assert.deepEqual(f.chat.handle({ ...request, op: "send", ...change, text: "PC draft", draftRevision: snapshot.draftRevision }),
      { status: "conflict" });
  }
  for (const state of ["working", "respond_on_pc", "compacting"] as const) {
    f.setActivity(state);
    assert.deepEqual(f.send(f.read().draftRevision), { status: "blocked" });
  }
  f.setActivity("idle");
  f.setQueued(true);
  assert.deepEqual(f.send(f.read().draftRevision), { status: "blocked" });
  f.setQueued(false);
  f.setDraft("newer PC draft");
  assert.deepEqual(f.send(snapshot.draftRevision), { status: "conflict" });
  assert.deepEqual(f.send(f.read().draftRevision), { status: "conflict" });
  assert.equal(f.read().draft, "newer PC draft");
  for (const draft of [null, " \t\n", "😀".repeat(4097)]) {
    f.setDraft(draft);
    assert.deepEqual(f.send(f.read().draftRevision, draft ?? "PC draft"), { status: "blocked" });
  }
  assert.deepEqual(f.sent, []);
  assert.equal(f.writes(), 0);
});

test("preserves the draft when handoff throws or changes the editor synchronously", () => {
  const f = fixture();
  const { draftRevision } = f.read();
  f.onSend(() => { throw new Error("handoff outcome unknown"); });
  assert.throws(() => f.send(draftRevision), /outcome unknown/);
  assert.equal(f.read().draft, "PC draft");
  assert.deepEqual(f.send(draftRevision), { status: "conflict" });
  f.onSend(() => f.setDraft("newer PC draft"));
  assert.deepEqual(f.send(f.read().draftRevision), { status: "ok" });
  assert.equal(f.read().draft, "newer PC draft");
  assert.equal(f.writes(), 0);
});

test("advertises send support on opt-in reads and invalidates revision and epoch on branch resets", () => {
  const f = fixture();
  assert.equal(f.read().sendEpoch, undefined);
  const before = f.read(true);
  assert.match(before.sendEpoch!, /^[a-f0-9]{32}$/);
  f.chat.invalidate();
  assert.equal(f.read(true).sendEpoch, before.sendEpoch);
  const fresh = f.read(true);
  f.chat.resetHistory();
  assert.notEqual(f.read(true).sendEpoch, before.sendEpoch);
  assert.deepEqual(f.send(fresh.draftRevision), { status: "conflict" });
});

test("opt-in reads retain long literal drafts but flag truncated and lossy user messages", () => {
  const text = "a".repeat(16 * 1024 - 4) + "😀";
  const user = (content: unknown) => ({ role: "user", content });
  assert.deepEqual(toMessage("id", user([{ type: "text", text }]), true), { id: "id", role: "user", text });
  assert.match(toMessage("id", user(text))!.text, /\[Truncated\]$/);
  assert.equal(toMessage("id", user(text))!.textComplete, undefined);
  for (const content of ["a".repeat(16 * 1024 + 1), "a\ud800", [
    { type: "text", text: "a".repeat(16 * 1024) }, { type: "text", text: "additional" },
  ]]) assert.equal(toMessage("id", user(content), true)!.textComplete, false);
});

test("bounds encoded history without truncating the draft or leaking non-text blocks", () => {
  const f = fixture();
  const draft = '"'.repeat(16 * 1024);
  f.setDraft(draft);
  assert.equal(toMessage("private", { role: "system", content: "system prompt" }), undefined);
  const tool = toMessage("result", { role: "toolResult", toolName: "bash", content: [{ type: "image", data: "private" }, { type: "text", text: "\tindent" }] });
  assert.deepEqual(tool, { id: "result", role: "tool", tool: "bash", text: "\tindent" });
  f.setMessages([tool!, ...Array.from({ length: 100 }, (_, i): Message => ({ id: `${i}`, role: "user", text: "\0".repeat(12 * 1024) }))]);
  const reply = f.read();
  assert.ok(reply.messages.length < 20);
  assert.deepEqual(reply.messages.at(-1), tool);
  assert.equal(reply.draft, draft);
  assert.equal(reply.subagents, null);
  assert.ok(Buffer.byteLength(JSON.stringify(reply)) + 1 <= RESPONSE_LIMIT);
});

test("opt-in history leaves room for the bridge's HTTP input capability", () => {
  const f = fixture();
  f.setDraft('"'.repeat(16 * 1024));
  const base = Buffer.byteLength(JSON.stringify(f.read(true)));
  const messages: Message[] = Array.from({ length: 3 }, (_, i) => ({ id: `${i}`, role: "tool", text: "\0".repeat(12 * 1024) }));
  const last: Message = { id: "older", role: "assistant", text: "" };
  const size = (message: Message) => Buffer.byteLength(JSON.stringify(message)) + 1;
  const room = RESPONSE_LIMIT - base - messages.reduce((total, message) => total + size(message), 0) - size(last) - 1;
  last.text = "\0".repeat(Math.floor(room / 6)) + "x".repeat(room % 6);
  f.setMessages([...messages, last]);
  const reply = f.read(true);
  assert.equal(reply.messages.length, 3);
  assert.ok(Buffer.byteLength(JSON.stringify({ ...reply, inputEnabled: false })) <= RESPONSE_LIMIT);
});

test("pane probe finds the exact pane among siblings and rejects stale or ineligible targets", () => {
  const row = ["123-456", "1", "$1", "@2", "%3", "/dev/pts/4", "0", "0", "0", ""];
  const sibling = ["123-456", "1", "$1", "@2", "%9", "/dev/pts/5", "0", "0", "0", `active:${instanceId}`];
  const parse = (row: string[]) => parsePaneList(`${sibling.join("\t")}\n${row.join("\t")}\n`, "123", "%3");
  assert.deepEqual(parse(row), { ...target, tty: "/dev/pts/4", marker: "", editable: true });
  for (const [column, value] of [[0, "101-456"], [1, "2"], [4, "%8"], [6, "1"]] as const) {
    const changed = [...row];
    changed[column] = value;
    assert.equal(parse(changed), undefined);
  }
  assert.ok(isForegroundProcStat("123 (app wi)th spaces) S 1 123 456 34820 123 0 0", 34820n));
  assert.ok(!isForegroundProcStat("123 (app) S 1 123 456 34820 999 0 0", 34820n));
  assert.ok(!isForegroundProcStat("123 (app) S 1 123 456 34820 123 0 0", 34821n));
});

test("Unix endpoint is private and dispatches at most once per connection", async () => {
  const directory = await mkdtemp(join(tmpdir(), "glowkin-chat-test-"));
  const path = join(directory, `${instanceId}.sock`);
  let calls = 0;
  const close = await openEndpoint(directory, instanceId, async (request) => {
    calls++;
    if (request.op === "send") throw new Error("handoff outcome unknown");
    return { status: "ok" };
  });
  assert.ok(close);
  try {
    assert.equal((await stat(path)).mode & 0o777, 0o600);
    assert.equal(await activeEndpointGone(directory, `active:${instanceId}`), false);
    assert.equal(await activeEndpointGone(directory, `active:${nonce()}`), true);
    function exchange(data: Buffer | string) {
      return new Promise<string>((resolve, reject) => {
        const client = createConnection(path, () => { client.end(data); });
        let reply = "";
        client.on("data", (chunk) => { reply += chunk; });
        client.on("end", () => resolve(reply));
        client.on("error", reject);
      });
    }
    const line = `${JSON.stringify(request)}\n`;
    assert.equal(await exchange(line), '{"status":"ok"}\n');
    assert.equal(await exchange(line + line), '{"status":"unavailable"}\n');
    assert.equal(await exchange(Buffer.concat([Buffer.alloc(REQUEST_LIMIT, 32), Buffer.from("\n")])), '{"status":"unavailable"}\n');
    assert.equal(calls, 1);
    const send = { ...request, op: "send", draftRevision: nonce(), text: "exact" };
    assert.equal(await exchange(`${JSON.stringify(send)}\n`), "");
    assert.equal(calls, 2);
  } finally {
    close();
    await rm(directory, { recursive: true, force: true });
  }
});


test("real Unix subscription sends only changed editor text and leaves revision invalidation independent", { timeout: 3500 }, async () => {
  const directory = await mkdtemp(join(tmpdir(), "glowkin-chat-draft-"));
  const path = join(directory, `${instanceId}.sock`);
  const f = fixture();
  let samples = 0;
  let exactTarget = true;
  const close = await openEndpoint(directory, instanceId, async (request) => {
    if (request.op === "edit") return f.chat.handle(request);
    if (request.op !== "subscribe") return { status: "unavailable" };
    if (request.instanceId !== instanceId || request.paneId !== target.paneId) return { status: "conflict" };
    return {
      sample: () => { samples++; return exactTarget ? f.chat.draftFrame() : undefined; },
      validate: async () => exactTarget,
    };
  });
  assert.ok(close);
  const clients: ReturnType<typeof createConnection>[] = [];
  async function connect(data: object) {
    const client = createConnection(path);
    clients.push(client);
    const lines = createInterface({ input: client })[Symbol.asyncIterator]();
    await once(client, "connect");
    client.write(`${JSON.stringify(data)}\n`);
    return { client, lines };
  }
  async function next(lines: AsyncIterator<string>) {
    const line = await lines.next();
    assert.equal(line.done, false);
    return JSON.parse(line.value!);
  }
  try {
    assert.equal(samples, 0);
    const rejected = await connect({ ...request, op: "subscribe", paneId: "%9" });
    assert.deepEqual(await next(rejected.lines), { status: "conflict" });
    assert.equal(samples, 0);

    const live = await connect({ ...request, op: "subscribe" });
    const initial = await next(live.lines);
    assert.equal(initial.draft, "PC draft");
    assert.equal(initial.editable, true);

    f.chat.invalidate(); // Cursor movement or typing then undo: no new text.
    const revisionOnly = await next(live.lines);
    assert.notEqual(revisionOnly.draftRevision, initial.draftRevision);
    assert.equal(Object.hasOwn(revisionOnly, "draft"), false);

    async function edit(revision: string) {
      const client = await connect({ ...request, op: "edit", draftRevision: revision, text: "phone\nπ", includeRevision: true });
      return next(client.lines);
    }
    assert.deepEqual(await edit(initial.draftRevision), { status: "conflict" });
    const ack = await edit(revisionOnly.draftRevision);
    assert.equal(ack.status, "ok");
    const echo = await next(live.lines);
    assert.equal(echo.draftRevision, ack.draftRevision);
    assert.equal(echo.draft, "phone\nπ");

    f.setActivity("respond_on_pc");
    const blocked = await next(live.lines);
    assert.equal(blocked.editable, false);
    assert.equal(Object.hasOwn(blocked, "draft"), false);
    assert.deepEqual(await edit(blocked.draftRevision), { status: "blocked" });
    f.setDraft(null);
    const unavailable = await next(live.lines);
    assert.equal(unavailable.draft, null);
    assert.equal(f.writes(), 1);
    assert.deepEqual(f.sent, []);

    exactTarget = false;
    assert.equal((await live.lines.next()).done, true);
    const done = samples;
    await delay(65);
    assert.equal(samples, done, "closed subscriber must stop sampling");
  } finally {
    clients.forEach((client) => client.destroy());
    close();
    await rm(directory, { recursive: true, force: true });
  }
});
