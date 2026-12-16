import { strict as assert } from "node:assert";
import { mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import type { ExtensionAPI, ExtensionCommandContext } from "@earendil-works/pi-coding-agent";
import { createChat, parseRequest, type ChatPort } from "./chat.ts";
import { registerNewSession } from "./new-session.ts";
import { savedSessionIdentity } from "./saved-session-socket.ts";
import { openEndpoint } from "./socket.ts";

const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3" };
const instanceId = "a".repeat(32);
const request = { ...target, instanceId, op: "newSession" as const };
const parse = (value: object) => parseRequest(Buffer.from(JSON.stringify(value)));

test("newSession parses only the exact target and operation", () => {
  assert.deepEqual(parse(request), request);
  for (const change of [
    { op: "new_session" }, { op: "newsession" }, { sessionId: 1 }, { generation: "0-456" },
    { windowId: "2" }, { paneId: "3" }, { instanceId: null }, { paneId: undefined },
    { name: "new" }, { text: "" }, { bridgeRevision: "b".repeat(32) },
  ]) assert.equal(parse({ ...request, ...change }), undefined);
});

function fixture() {
  type Command = Parameters<ExtensionAPI["registerCommand"]>[1];
  type Catalog = ReturnType<ExtensionAPI["getCommands"]>;
  const state = {
    draft: "" as string | null, idle: true, queued: false, custom: false, uiBlocked: false, live: true,
    validate: async (): Promise<boolean | undefined> => true,
    onSwitch: async () => ({ cancelled: true }), defer: false, historyPending: false,
    cwd: tmpdir(),
  };
  const resumed: string[] = [];
  const ctx = {
    get cwd() { return state.cwd; },
    isIdle: () => state.idle,
    hasPendingMessages: () => state.queued,
    ui: { getEditorComponent: () => state.custom ? () => {} : undefined, getEditorText: () => state.draft },
    newSession: async (...args: unknown[]) => {
      assert.deepEqual(args, []);
      switches++;
      return state.onSwitch();
    },
    switchSession: async (path: string) => {
      resumed.push(path);
      return state.onSwitch();
    },
  } as unknown as ExtensionCommandContext;
  let calls = 0;
  let switches = 0;
  let name = "";
  let handler!: Command["handler"];
  const catalog: Catalog = [];
  const session = registerNewSession({
    registerCommand: (registered, command) => {
      name = registered;
      handler = command.handler;
      catalog.push({ name, source: "extension", sourceInfo: {} as Catalog[number]["sourceInfo"] });
    },
    getCommands: () => catalog,
    sendUserMessage: (content, options) => {
      calls++;
      assert.equal(content, `/${name}`);
      assert.deepEqual(options, { expandPromptTemplates: true });
      if (!state.defer) void handler("", ctx).catch(() => {});
    },
  });
  const guard = {
    target, instanceId, context: ctx, live: () => state.live, uiBlocked: () => state.uiBlocked,
    validate: () => state.validate(), mutationBlocked: () => state.historyPending,
  };
  return {
    state, catalog, name, session, guard, resumed,
    calls: () => calls, switches: () => switches, invoke: () => handler("", ctx),
    run: (flush: () => Promise<boolean>, change?: Partial<typeof request>) =>
      session.request({ ...request, ...change }, guard, flush),
  };
}

const rejectFlush = async (): Promise<boolean> => assert.fail("unexpected acceptance");
const blockers = [
  { idle: false }, { queued: true }, { custom: true }, { uiBlocked: true },
  { draft: "draft" }, { draft: " \t\n" }, { draft: null },
];

test("admission rejects stale targets and unsafe editor or session states without writing the draft", async () => {
  const f = fixture();
  for (const change of [{ sessionId: "$7" }, { generation: "123-457" }, { windowId: "@5" }, { paneId: "%5" }, { instanceId: "b".repeat(32) }]) {
    assert.deepEqual(await f.run(rejectFlush, change), { status: "conflict" });
  }
  f.state.live = false;
  assert.deepEqual(await f.run(rejectFlush), { status: "conflict" });
  f.state.live = true;
  f.state.validate = async () => false;
  assert.deepEqual(await f.run(rejectFlush), { status: "conflict" });
  f.state.validate = async () => undefined;
  await assert.rejects(f.run(rejectFlush), /Cannot verify Pi pane/);
  f.state.validate = async () => true;
  const initial = { ...f.state };
  for (const change of [...blockers, { historyPending: true }]) {
    Object.assign(f.state, initial, change);
    assert.deepEqual(await f.run(rejectFlush), { status: "blocked" });
    assert.deepEqual(f.state, { ...initial, ...change });
  }
  assert.equal(f.calls(), 0);
  assert.equal(f.switches(), 0);
});

test("the internal command requires a live exact extension entry and is never discoverable or runnable through chat commands", async () => {
  const f = fixture();
  assert.match(f.name, /^glowkin-new-session-[a-f0-9]{32}$/);
  assert.notEqual(f.name, fixture().name);
  const entry = f.catalog[0]!;
  const port: ChatPort = {
    activity: () => "idle", queued: () => false, history: () => [], subagents: () => ({ running: null }),
    getDraft: () => assert.fail("draft read"), setDraft: () => assert.fail("draft write"), send: () => assert.fail("literal Send"),
    commands: { getCommands: () => f.catalog, editorBlocked: () => false, sendUserMessage: () => assert.fail("generic handoff") },
  };
  const chat = createChat(instanceId, target, port);
  const list = chat.handle({ ...request, op: "listCommands" });
  assert.ok("commandRevision" in list);
  assert.deepEqual(list.commands, []);
  assert.deepEqual(chat.handle({ ...request, op: "runCommand", commandRevision: list.commandRevision, arguments: "", name: f.name }),
    { status: "conflict" });

  await f.invoke(); // No in-memory operation was armed.
  for (const entries of [[], [{ ...entry, source: "prompt" as const }], [{ ...entry, name: `${f.name}:1` }], [entry, entry]]) {
    f.catalog.splice(0, f.catalog.length, ...entries);
    assert.deepEqual(await f.run(rejectFlush), { status: "unavailable" });
  }
  assert.equal(f.calls(), 0);
  f.catalog.splice(0, f.catalog.length, entry);
  f.state.defer = true;
  assert.deepEqual(await f.run(rejectFlush), { status: "blocked" });
  await f.invoke(); // Even if Pi dispatches the deferred command, it cannot switch.
  assert.equal(f.switches(), 0);
});

test("holds one reservation through validation, acceptance and Pi's switch hook", async () => {
  const f = fixture();
  const validation = Promise.withResolvers<boolean>();
  const flushing = Promise.withResolvers<boolean>();
  const flushStarted = Promise.withResolvers<void>();
  const inHook = Promise.withResolvers<void>();
  const hook = Promise.withResolvers<{ cancelled: boolean }>();
  f.state.validate = () => validation.promise;
  f.state.onSwitch = () => { inHook.resolve(); return hook.promise; };
  const switching = f.run(() => { flushStarted.resolve(); return flushing.promise; });
  assert.ok(f.session.isPending());
  assert.deepEqual(await f.run(rejectFlush), { status: "blocked" });
  validation.resolve(true);
  await flushStarted.promise;
  assert.equal(f.switches(), 0);
  const edit = { ...request, op: "edit" as const, text: "", draftRevision: instanceId };
  for (const mutation of [edit, { ...edit, op: "send" as const }, {
    ...request, op: "runCommand" as const, name: "review", arguments: "", commandRevision: instanceId,
  }]) assert.ok(f.session.blocksMutation(mutation));
  assert.ok(!f.session.blocksMutation({ ...request, op: "read" }));
  await f.invoke(); // One-shot claim even while the original handler is running.
  assert.deepEqual(await f.run(rejectFlush), { status: "blocked" });
  flushing.resolve(true);
  await inHook.promise;
  assert.ok(f.session.blocksMutation(edit));
  assert.deepEqual(await f.run(rejectFlush), { status: "blocked" });
  hook.resolve({ cancelled: true });
  await switching;
  assert.ok(!f.session.isPending());
  assert.ok(!f.session.blocksMutation(edit));
  assert.equal(f.calls(), 1);
  assert.equal(f.switches(), 1);
});

test("failed flush and changed live state after acceptance do not switch and release the reservation", async () => {
  const f = fixture();
  assert.equal(await f.run(async () => false), undefined);
  assert.equal(f.switches(), 0);
  const initial = { ...f.state };
  for (const change of [...blockers, { live: false }, { validate: async () => false }, { validate: async () => undefined }]) {
    Object.assign(f.state, initial);
    assert.equal(await f.run(async () => { Object.assign(f.state, change); return true; }), undefined);
    assert.equal(f.switches(), 0);
  }
  Object.assign(f.state, initial);
  assert.equal(await f.run(async () => true), undefined);
  assert.equal(f.switches(), 1);
});

test("local socket flushes acceptance before Pi shutdown and never switches on a closed endpoint", { timeout: 3500 }, async () => {
  const f = fixture();
  const directory = await mkdtemp(join(tmpdir(), "glowkin-new-session-"));
  const path = join(directory, `${instanceId}.sock`);
  let close: (() => void) | undefined;
  try {
    let completed = Promise.withResolvers<void>();
    async function listen() {
      close = await openEndpoint(directory, instanceId, async (value, _connected, flush) => {
        if (value.op !== "newSession") return { status: "unavailable" };
        try {
          return await f.session.request(value, f.guard, flush);
        } finally {
          completed.resolve();
        }
      });
      assert.ok(close);
    }
    function exchange() {
      return new Promise<string>((resolve, reject) => {
        const client = createConnection(path, () => { client.end(`${JSON.stringify(request)}\n`); });
        let reply = "";
        client.on("data", (chunk) => { reply += chunk; });
        client.on("error", reject);
        client.on("end", () => resolve(reply));
      });
    }
    const probing = Promise.withResolvers<void>();
    const probe = Promise.withResolvers<boolean>();
    f.state.validate = () => { probing.resolve(); return probe.promise; };
    await listen();
    const lost = exchange();
    await probing.promise;
    close!();
    assert.equal(await lost, "");
    probe.resolve(true);
    await completed.promise;
    assert.equal(f.switches(), 0);

    completed = Promise.withResolvers<void>();
    f.state.validate = async () => true;
    f.state.onSwitch = async () => { close!(); return { cancelled: false }; };
    await listen();
    assert.equal(await exchange(), '{"status":"ok"}\n');
    await completed.promise;
    assert.equal(f.switches(), 1);
  } finally {
    close?.();
    await rm(directory, { recursive: true, force: true });
  }
});

test("saved-session socket requests require exact fields and an absolute host file", () => {
  const identity = { ...request, op: "savedSessionIdentity" };
  const resume = { ...request, op: "resumeSavedSession", savedSessionId: "saved-1", sessionFile: "/host/session.jsonl" };
  assert.deepEqual(parse(identity), identity);
  assert.deepEqual(parse(resume), resume);
  assert.equal(parse({ ...identity, cwd: "/host" }), undefined);
  for (const change of [
    { savedSessionId: undefined }, { savedSessionId: "../saved" }, { sessionFile: "session.jsonl" },
    { sessionFile: "/host/\0session.jsonl" }, { sessionFile: "file:///host/session.jsonl" }, { cwd: "/host" },
  ]) assert.equal(parse({ ...resume, ...change }), undefined);
});

test("saved identity uses Pi's active cwd, not the file header", () => {
  const ctx = {
    cwd: "/active",
    sessionManager: {
      getSessionId: () => "saved-1",
      getSessionFile: () => "/storage/chat.jsonl",
      getHeader: () => ({ cwd: "/old" }),
    },
  } as unknown as ExtensionCommandContext;
  assert.deepEqual(savedSessionIdentity(ctx), {
    status: "ok", cwd: "/active", savedSessionId: "saved-1", sessionFile: "/storage/chat.jsonl",
  });
});

test("resume rejects stale, busy, queued, drafted and mismatched requests; acceptance does not promise a switch", { timeout: 3500 }, async () => {
  const f = fixture();
  const directory = await mkdtemp(join(tmpdir(), "glowkin-resume-"));
  const sessionFile = join(directory, "saved.jsonl");
  const resume = { ...request, op: "resumeSavedSession" as const, savedSessionId: "saved-1", sessionFile };
  const path = join(directory, `${instanceId}.sock`);
  let close: (() => void) | undefined;
  let completed = Promise.withResolvers<void>();
  let checks = 0;
  function header(id: string, cwd: string) {
    return writeFile(sessionFile, `${JSON.stringify({ type: "session", version: 3, id, cwd })}\n`);
  }
  async function exchange(change?: Partial<typeof resume>) {
    completed = Promise.withResolvers<void>();
    const reply = await new Promise<string>((resolve, reject) => {
      const client = createConnection(path, () => { client.end(`${JSON.stringify({ ...resume, ...change })}\n`); });
      let reply = "";
      client.on("data", (chunk) => { reply += chunk; });
      client.on("error", reject);
      client.on("end", () => resolve(reply));
    });
    await completed.promise;
    return JSON.parse(reply).status;
  }
  try {
    f.state.cwd = directory;
    await header(resume.savedSessionId, directory);
    close = await openEndpoint(directory, instanceId, async (value, _connected, flush) => {
      if (value.op !== "resumeSavedSession") return { status: "unavailable" };
      try {
        return await f.session.request(value, f.guard, flush);
      } finally {
        completed.resolve();
      }
    });
    assert.ok(close);
    assert.equal(await exchange({ instanceId: "b".repeat(32) }), "conflict");
    const initial = { ...f.state };
    for (const blocker of blockers) {
      Object.assign(f.state, initial, blocker);
      assert.equal(await exchange(), "blocked");
      assert.deepEqual(f.state, { ...initial, ...blocker });
    }
    Object.assign(f.state, initial);
    assert.equal(await exchange({ savedSessionId: "another" }), "conflict");
    assert.equal(await exchange({ sessionFile: join(directory, "missing.jsonl") }), "conflict");
    await header(resume.savedSessionId, tmpdir());
    assert.equal(await exchange(), "conflict");
    await header(resume.savedSessionId, directory);
    assert.equal(f.calls(), 0);

    f.state.validate = async () => {
      if (++checks === 2) f.state.draft = "typed after admission";
      return true;
    };
    assert.equal(await exchange(), "ok");
    assert.deepEqual(f.resumed, []);
    assert.equal(f.state.draft, "typed after admission");

    checks = 0;
    f.state.draft = "";
    f.state.validate = async () => {
      if (++checks === 2) await header("replaced", directory);
      return true;
    };
    assert.equal(await exchange(), "ok");
    assert.deepEqual(f.resumed, []);

    const alias = join(directory, "cwd-alias");
    await symlink(directory, alias);
    await header(resume.savedSessionId, alias);
    f.state.validate = async () => true;
    assert.equal(await exchange(), "ok"); // Pi can cancel; don't retry.
    assert.deepEqual(f.resumed, [sessionFile]);
    assert.equal(f.switches(), 0);
    assert.ok(!f.session.isPending());
  } finally {
    close?.();
    await rm(directory, { recursive: true, force: true });
  }
});
