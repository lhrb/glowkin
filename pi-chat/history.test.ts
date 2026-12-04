import { strict as assert } from "node:assert";
import { mkdtemp, rm } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import type { ExtensionAPI, ExtensionCommandContext } from "@earendil-works/pi-coding-agent";
import { parseRequest, RESPONSE_LIMIT } from "./chat.ts";
import { registerHistory } from "./history.ts";
import { openEndpoint } from "./socket.ts";

const instanceId = "a".repeat(32);
const operationId = "b".repeat(32);
const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3", instanceId };
const listRequest = { ...target, op: "listHistory" as const };
const navigateRequest = { ...target, op: "navigateHistory" as const, revision: instanceId, nodeId: "user", summarize: false, operationId };
const parse = (value: object) => parseRequest(Buffer.from(JSON.stringify(value)));
const noFlush = async (): Promise<boolean> => assert.fail("unexpected acceptance");

function entry(id: string, parentId: string | null, fields: Record<string, unknown> = {}) {
  return { id, parentId, type: "message", message: { role: "user", content: `Text for ${id}` }, ...fields };
}

function fixture(entries = [entry("user", null), entry("assistant", "user", {
  message: { role: "assistant", content: "Reply" },
})]) {
  type Command = Parameters<ExtensionAPI["registerCommand"]>[1];
  type Catalog = ReturnType<ExtensionAPI["getCommands"]>;
  const state = {
    leaf: entries.at(-1)?.id ?? null,
    idle: true, queued: false, blocked: false, custom: false, draft: "", model: true, live: true, defer: false,
    newSessionPending: false,
    validate: async (): Promise<boolean | undefined> => true,
    onNavigate: async () => ({ cancelled: false }),
  };
  const session = {
    getEntries: () => entries,
    getEntry: (id: string) => entries.findLast((e) => e.id === id),
    getLeafId: () => state.leaf,
  } as unknown as ExtensionCommandContext["sessionManager"];
  let calls = 0;
  let navigations = 0;
  const ctx = {
    sessionManager: session,
    isIdle: () => state.idle,
    hasPendingMessages: () => state.queued,
    ui: { getEditorComponent: () => state.custom ? () => {} : undefined, getEditorText: () => state.draft },
    get model() { return state.model ? {} : undefined; },
    navigateTree: async (id: string, options: { summarize: boolean }) => {
      navigations++;
      assert.deepEqual({ id, options }, { id: "user", options: { summarize: false } });
      return state.onNavigate();
    },
  } as unknown as ExtensionCommandContext;
  let name = "";
  let handler!: Command["handler"];
  const catalog: Catalog = [];
  const history = registerHistory({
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
      if (!state.defer) void handler("", ctx);
    },
  });
  const guard = {
    context: ctx, live: () => state.live, uiBlocked: () => state.blocked,
    validate: () => state.validate(), newSessionPending: () => state.newSessionPending,
  };
  const list = () => history.list(session);
  return {
    history, state, list, catalog, name,
    calls: () => calls, navigations: () => navigations, invoke: () => handler("", ctx),
    run: (flush: () => Promise<boolean>, change?: Partial<typeof navigateRequest>) =>
      history.navigate({ ...navigateRequest, revision: list().revision, ...change }, guard, flush),
    navigate: (request: typeof navigateRequest, flush: () => Promise<boolean>) => history.navigate(request, guard, flush),
  };
}

test("history only parses exact target and operation fields", () => {
  assert.deepEqual(parse(listRequest), listRequest);
  assert.deepEqual(parse(navigateRequest), navigateRequest);
  assert.equal(parse({ ...listRequest, nodeId: "user" }), undefined);
  for (const change of [
    { paneId: "3" }, { revision: "A".repeat(32) }, { nodeId: "" }, { nodeId: "a".repeat(65) },
    { nodeId: "a\n" }, { nodeId: "é" }, { summarize: 0 }, { summarize: undefined }, { operationId: "bad" }, { extra: true },
  ]) assert.equal(parse({ ...navigateRequest, ...change }), undefined);
});

test("projects visible entries in append order, reconnecting across hidden entries", () => {
  const f = fixture([
    entry("user", null, { message: { role: "user", content: [
      { type: "image", data: "secret pixels" }, { type: "text", text: " hello\r\nworld\u200d\u2029!" },
    ] } }),
    entry("tool", "user", { message: { role: "toolResult", content: "tool internals" } }),
    entry("toolOnly", "tool", { message: { role: "assistant", content: [{ type: "toolCall", arguments: "secret" }] } }),
    entry("summary", "toolOnly", { type: "branch_summary", summary: "Summary", details: { secret: true } }),
    entry("hidden", "summary", { type: "custom_message", display: false, content: "hidden content" }),
    entry("shown", "hidden", { type: "custom_message", display: true, content: "Visible", customType: "metadata" }),
    entry("bad.id", "user"),
    entry("sibling", "bad.id", { type: "compaction", summary: "Compact", tokensBefore: 100 }),
    entry("metadata", "shown", { type: "custom", data: "metadata" }),
  ]);
  const snapshot = f.list();
  assert.match(snapshot.revision, /^[a-f0-9]{32}$/);
  assert.equal(snapshot.currentId, "shown");
  assert.deepEqual(snapshot.nodes, [
    { id: "user", parentId: null, label: "User: hello world !" },
    { id: "summary", parentId: "user", label: "Branch summary: Summary" },
    { id: "shown", parentId: "summary", label: "Message: Visible" },
    { id: "sibling", parentId: "user", label: "Compaction: Compact" },
  ]);
  assert.deepEqual(f.list(), snapshot);
  f.state.leaf = "shown";
  assert.equal(f.list().currentId, snapshot.currentId);
  assert.notEqual(f.list().revision, snapshot.revision); // Same displayed point, different raw leaf.
  const latest = f.list();
  f.history.invalidate(); // PC session_tree hook can fire after an away-and-back change.
  assert.notEqual(f.list().revision, latest.revision);
});

test("keeps the active historical point, newest remaining entries, and a bounded encoded reply", () => {
  const id = (i: number) => i.toString().padStart(64, "a");
  const entries = Array.from({ length: 600 }, (_, i) => entry(id(i), i ? id(i - 1) : null, {
    message: { role: "user", content: '\\"'.repeat(250) + "🙂" },
  }));
  const f = fixture(entries);
  f.state.leaf = id(5);
  assert.deepEqual(f.list().nodes.map((node) => node.id), [id(5), ...entries.slice(-511).map((e) => e.id)]);
  const snapshot = f.list();
  assert.equal(snapshot.currentId, id(5));
  assert.equal(snapshot.nodes[1]?.parentId, id(5));
  assert.equal(snapshot.nodes.at(-1)?.parentId, id(598));
  for (const { label } of snapshot.nodes) assert.ok(Buffer.byteLength(JSON.stringify(label)) <= 256);
  assert.ok(Buffer.byteLength(`${JSON.stringify(snapshot)}\n`) <= RESPONSE_LIMIT);
});

test("rejects unsafe editor/work states, stale points and command collisions before acceptance", async () => {
  const f = fixture();
  const initial = { ...f.state };
  for (const change of [
    { idle: false }, { queued: true }, { blocked: true }, { custom: true },
    { draft: "nonempty" }, { draft: " \t\n" }, { newSessionPending: true },
  ]) {
    Object.assign(f.state, initial, change);
    assert.deepEqual(await f.run(noFlush), { status: "blocked" });
    assert.deepEqual(f.state, { ...initial, ...change });
  }
  Object.assign(f.state, initial, { model: false });
  assert.deepEqual(await f.run(noFlush, { summarize: true }), { status: "blocked" });
  assert.deepEqual(await f.run(noFlush, { nodeId: "hidden" }), { status: "conflict" });
  assert.deepEqual(await f.run(noFlush, { revision: operationId }), { status: "conflict" });
  assert.match(f.name, /^glowkin-navigate-history-[a-f0-9]{32}$/);
  assert.notEqual(f.name, fixture().name);
  f.catalog.push(f.catalog[0]!);
  assert.deepEqual(await f.run(noFlush), { status: "unavailable" });
  assert.equal(f.calls(), 0);
  assert.equal(f.list().navigation, undefined);
});

test("flush failure never dispatches, rechecks reject changed state, and inconclusive results are uncertain", async () => {
  const f = fixture();
  assert.equal(await f.run(async () => false), undefined);
  assert.equal(f.list().navigation, undefined);
  assert.equal(await f.run(async () => { f.state.draft = " "; return true; }), undefined);
  assert.deepEqual(f.list().navigation, { id: operationId, state: "cancelled" });
  f.state.draft = "";
  assert.deepEqual(await f.run(noFlush), { status: "conflict" });
  const id = "c".repeat(32);
  const validation = Promise.withResolvers<boolean>();
  f.state.validate = () => validation.promise;
  const attempt = f.run(async () => true, { operationId: id });
  f.state.leaf = "user";
  validation.resolve(true);
  await attempt;
  assert.equal(f.calls(), 0);
  assert.deepEqual(f.list().navigation, { id, state: "cancelled" });
  f.state.validate = async () => undefined;
  await f.run(async () => true);
  assert.equal(f.calls(), 0);
  assert.deepEqual(f.list().navigation, { id: operationId, state: "uncertain" });

  f.state.validate = async () => true;
  f.state.defer = true;
  await f.run(async () => true, { operationId: id });
  await f.invoke();
  assert.equal(f.navigations(), 0);
  assert.deepEqual(f.list().navigation, { id, state: "uncertain" });
  f.state.defer = false;
  f.state.onNavigate = async () => { throw new Error("native navigation failed"); };
  await f.run(async () => true);
  assert.equal(f.navigations(), 1);
  assert.deepEqual(f.list().navigation, { id: operationId, state: "uncertain" });
  await f.run(async () => false, { operationId: id });
  assert.deepEqual(f.list().navigation, { id: operationId, state: "uncertain" });
  f.state.onNavigate = async () => ({ cancelled: true });
  await f.run(async () => true, { operationId: id });
  assert.deepEqual(f.list().navigation, { id, state: "cancelled" });
});

test("socket admission precedes completion; Pi can restore a draft and land before the selected point", { timeout: 3500 }, async () => {
  const f = fixture();
  const directory = await mkdtemp(join(tmpdir(), "glowkin-history-"));
  let close: (() => void) | undefined;
  try {
    const entered = Promise.withResolvers<void>();
    const complete = Promise.withResolvers<{ cancelled: boolean }>();
    const finished = Promise.withResolvers<void>();
    f.state.onNavigate = async () => {
      entered.resolve();
      const result = await complete.promise;
      f.state.leaf = null; // Pi navigates to the selected user entry's parent.
      f.state.draft = "Text for user";
      f.history.invalidate();
      return result;
    };
    close = await openEndpoint(directory, instanceId, async (request, _connected, flush) => {
      if (request.op === "listHistory") return f.list();
      if (request.op !== "navigateHistory") return { status: "unavailable" };
      try {
        return await f.navigate(request, flush);
      } finally {
        finished.resolve();
      }
    });
    assert.ok(close);
    function exchange(request: object) {
      return new Promise<string>((resolve, reject) => {
        const client = createConnection(join(directory, `${instanceId}.sock`), () => client.end(`${JSON.stringify(request)}\n`));
        let reply = "";
        client.on("data", (chunk) => { reply += chunk; });
        client.on("error", reject);
        client.on("end", () => resolve(reply));
      });
    }
    const before = JSON.parse(await exchange(listRequest));
    assert.equal(await exchange({ ...navigateRequest, revision: before.revision }), '{"status":"ok"}\n');
    await entered.promise;
    assert.deepEqual(JSON.parse(await exchange(listRequest)).navigation, { id: operationId, state: "pending" });
    assert.deepEqual(await f.run(noFlush), { status: "blocked" });
    const draft = { ...target, draftRevision: operationId, text: "" };
    for (const request of [
      { ...draft, op: "edit" }, { ...draft, op: "send" },
      { ...target, op: "runCommand", name: "review", arguments: "", commandRevision: operationId },
      { ...target, op: "stopRun", stopRevision: operationId },
    ] as const) assert.ok(f.history.blocksMutation(request));
    assert.ok(f.history.isPending());
    await f.invoke();
    assert.equal(f.navigations(), 1);
    complete.resolve({ cancelled: false });
    await finished.promise;
    const after = JSON.parse(await exchange(listRequest));
    assert.deepEqual(after.navigation, { id: operationId, state: "succeeded" });
    assert.equal(after.currentId, null);
    assert.notEqual(after.revision, before.revision);
    assert.equal(f.state.draft, "Text for user");
    assert.ok(!f.history.isPending());
  } finally {
    close?.();
    await rm(directory, { recursive: true, force: true });
  }
});
