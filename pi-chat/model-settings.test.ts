import { strict as assert } from "node:assert";
import { mkdtemp, rm } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { parseRequest, type Request } from "./chat.ts";
import { createModelSettings, type ModelSettingsOperation } from "./model-settings.ts";
import { openEndpoint } from "./socket.ts";

const instanceId = "a".repeat(32);
const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3", instanceId };
const read = { op: "readModelSettings" } as const;
const set = (revision: string, change: Extract<ModelSettingsOperation, { op: "setModelSettings" }>["change"]) =>
  ({ op: "setModelSettings", revision, change }) as const;
const choose = (revision: string, id: string) => set(revision, { kind: "model", provider: "example", id });

const parse = (request: object) => parseRequest(Buffer.from(JSON.stringify({ ...target, ...request })));

test("model settings parse exact socket bodies and enforce UTF-8 identifier limits", () => {
  const revision = "b".repeat(32);
  for (const request of [read, choose(revision, "😀".repeat(64)), set(revision, { kind: "effort", effort: "xhigh" })]) {
    assert.deepEqual(parse(request), { ...target, ...request });
  }
  for (const request of [
    { ...read, bridgeRevision: revision }, { op: "readmodelsettings" },
    choose("B".repeat(32), "test"), choose(revision, ""), choose(revision, "😀".repeat(65)), choose(revision, "\ud800"),
    { ...choose(revision, "test"), change: { kind: "model", provider: "", id: "test" } },
    { ...choose(revision, "test"), change: { kind: "model", provider: "example", id: "test", effort: "high" } },
    { ...choose(revision, "test"), change: null },
    { ...choose(revision, "test"), change: { kind: "effort", effort: 1 } },
    { ...read, paneId: "@3" },
  ]) assert.equal(parse(request), undefined);
});

type Model = NonNullable<Parameters<typeof createModelSettings>[1]["model"]>;
type Effort = ReturnType<Parameters<typeof createModelSettings>[0]["getThinkingLevel"]>;
function model(id: string, name = id): Model {
  return {
    provider: "example", id, name, api: "openai-completions", baseUrl: "https://private.example",
    reasoning: true, input: ["text"], contextWindow: 2048, maxTokens: 1024,
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
  };
}

function fixture() {
  const first = model("first");
  const second = model("second", "😀".repeat(129));
  const outside = model("outside");
  const state = {
    current: outside as Model | undefined,
    effort: "off" as Effort,
    available: [first, second, outside],
    scope: [] as { model: Model; thinkingLevel?: Effort }[],
    blocked: false,
    live: true,
    beforeModel: async () => true,
  };
  const writes: ["model" | "effort", string][] = [];
  const settings = createModelSettings({
    async setModel(candidate) {
      writes.push(["model", candidate.id]);
      if (!await state.beforeModel()) return false;
      state.current = candidate;
      state.effort = "off";
      return true;
    },
    getThinkingLevel: () => state.effort,
    setThinkingLevel(level) { writes.push(["effort", level]); state.effort = level; },
  }, {
    get model() { return state.current; },
    get scopedModels() { return state.scope; },
    modelRegistry: { getAvailable: () => state.available },
  }, ({ id }) => id === "second" ? ["off", "high", "xhigh"] : ["off"], {
    blocked: () => state.blocked,
    live: () => state.live,
  });
  return {
    state, first, second, outside, writes, settings,
    async read() {
      const reply = await settings.handle(read);
      assert.equal(reply.status, "ok");
      return reply;
    },
  };
}

test("reads live scope in scope order and projects only bounded catalog and active-model metadata", async () => {
  const f = fixture();
  f.state.available.push(model(""), model("😀".repeat(65)));
  const full = await f.read();
  assert.deepEqual(full.models.map(({ id }) => id), ["first", "second", "outside"]);
  f.state.scope = [{ model: f.second }, { model: model("missing") }, { model: f.first }];
  const scoped = await f.read();
  assert.notEqual(scoped.revision, full.revision);
  assert.deepEqual(scoped.models, [
    { provider: "example", id: "second", name: "😀".repeat(128) },
    { provider: "example", id: "first", name: "first" },
  ]);
  assert.deepEqual(scoped.model, { provider: "example", id: "outside", name: "outside" });
  assert.deepEqual(scoped.efforts, ["off"]);
  assert.match(scoped.revision, /^[0-9a-f]{32}$/);
  assert.equal((await f.read()).revision, scoped.revision);
  f.state.available = [f.outside];
  assert.deepEqual((await f.read()).models, []);
  f.state.current = undefined;
  const none = await f.read();
  assert.equal(none.model, null);
  assert.deepEqual(none.efforts, []);
  assert.equal(none.effort, "off");
});

test("writes revalidate live options and pins and return freshly confirmed settings", async () => {
  const f = fixture();
  f.state.scope = [{ model: f.second, thinkingLevel: "high" }];
  const initial = await f.read();
  assert.deepEqual(await f.settings.handle(choose(initial.revision, "outside")), { status: "conflict" });
  assert.deepEqual(await f.settings.handle(set(initial.revision, { kind: "effort", effort: "high" })), { status: "conflict" });
  f.state.blocked = true;
  assert.deepEqual(await f.settings.handle(choose(initial.revision, "second")), { status: "blocked" });
  assert.equal((await f.read()).revision, initial.revision);
  f.state.blocked = false;
  f.state.scope[0]!.thinkingLevel = "xhigh";
  assert.deepEqual(await f.settings.handle(choose(initial.revision, "second")), { status: "conflict" });
  const pinned = await f.read();
  f.state.available = [f.outside];
  assert.deepEqual(await f.settings.handle(choose(pinned.revision, "second")), { status: "conflict" });
  assert.deepEqual(f.writes, []);
  f.state.available.push(f.second);
  const latest = await f.read();
  const selected = await f.settings.handle(choose(latest.revision, "second"));
  assert.equal(selected.status, "ok");
  assert.deepEqual(selected.model, selected.models[0]);
  assert.deepEqual(selected.efforts, ["off", "high", "xhigh"]);
  assert.equal(selected.effort, "xhigh");
  const effort = set(selected.revision, { kind: "effort", effort: "high" });
  const changed = await f.settings.handle(effort);
  assert.equal(changed.status, "ok");
  assert.equal(changed.effort, "high");
  assert.deepEqual(await f.settings.handle(effort), { status: "conflict" });
  assert.deepEqual(f.writes, [["model", "second"], ["effort", "xhigh"], ["effort", "high"]]);
});

test("a model handoff reserves writes and never applies a pin after the session is no longer live", async () => {
  const f = fixture();
  f.state.scope = [{ model: f.second, thinkingLevel: "high" }];
  const initial = await f.read();
  const handoff = Promise.withResolvers<boolean>();
  f.state.beforeModel = () => handoff.promise;
  const request = choose(initial.revision, "second");
  const pending = f.settings.handle(request);
  assert.deepEqual(await f.settings.handle(set(initial.revision, { kind: "effort", effort: "off" })), { status: "blocked" });
  f.state.live = false;
  handoff.resolve(true);
  await assert.rejects(pending);
  f.state.live = true;
  assert.deepEqual(await f.settings.handle(request), { status: "conflict" });
  assert.deepEqual(f.writes, [["model", "second"]]);
});

test("Unix socket returns confirmed settings, distinguishes a failed handoff, and caps encoded replies", async () => {
  const f = fixture();
  const directory = await mkdtemp(join(tmpdir(), "glowkin-model-settings-"));
  const path = join(directory, `${instanceId}.sock`);
  let close: (() => void) | undefined;
  function exchange(request: ModelSettingsOperation) {
    const body: Request = { ...target, ...request };
    return new Promise<string>((resolve, reject) => {
      const client = createConnection(path, () => { client.end(`${JSON.stringify(body)}\n`); });
      let reply = "";
      client.on("data", (chunk) => { reply += chunk; });
      client.on("error", reject);
      client.on("end", () => resolve(reply));
    });
  }
  try {
    close = await openEndpoint(directory, instanceId, async (request) => {
      if (request.op === "readModelSettings" || request.op === "setModelSettings") return f.settings.handle(request);
    });
    assert.ok(close);
    const initial = JSON.parse(await exchange(read));
    const selected = JSON.parse(await exchange(choose(initial.revision, "second")));
    assert.equal(selected.status, "ok");
    assert.equal(selected.model.id, "second");
    f.state.beforeModel = async () => false;
    const refused = choose(selected.revision, "first");
    assert.equal(await exchange(refused), ""); // Unavailable/uncertain, not an unsupported operation.
    assert.deepEqual(JSON.parse(await exchange(refused)), { status: "conflict" });
    f.state.available = Array.from({ length: 100 }, (_, i) => model(`${i}`, "\x00".repeat(512)));
    assert.equal(await exchange(read), "");
  } finally {
    close?.();
    await rm(directory, { recursive: true, force: true });
  }
});
