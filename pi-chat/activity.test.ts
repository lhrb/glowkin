import { strict as assert } from "node:assert";
import { mkdtemp, rm } from "node:fs/promises";
import { createConnection } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { activityLabel, fileToolTarget, readSubagents, type SubagentsService } from "./activity.ts";
import { createChat, RESPONSE_LIMIT, toMessage, type Message } from "./chat.ts";
import { openEndpoint } from "./socket.ts";

const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3" };
const instanceId = "a".repeat(32);
const request = { ...target, instanceId, op: "read" as const, includeSend: true as const };

function fixture(messages: Message[], service?: SubagentsService) {
  const chat = createChat(instanceId, target, {
    getDraft: () => "PC draft", setDraft: () => {}, send: () => {},
    activity: () => "working", queued: () => false,
    history: () => messages,
    subagents: (includeActivity, includeSubagentSignals) => readSubagents(service, includeActivity, includeSubagentSignals),
    work: () => ({ tool: { name: "edit", target: fileToolTarget("edit", { path: "/private/source.ts" }) },
      promptTitle: activityLabel("Confirm\nedit") }),
  });
  const read = (includeActivity?: true, includeSubagentSignals?: true) => {
    const reply = chat.handle({ ...request, includeActivity, includeSubagentSignals });
    assert.ok(reply.status === "ok" && "messages" in reply);
    return reply;
  };
  return { chat, read };
}

const user = (id: string, text = "literal draft"): Message => ({ id, role: "user", text });
const assistant = (id: string, stopReason: string, content = "", errorMessage?: string) =>
  toMessage(id, { role: "assistant", content, stopReason, errorMessage }, true, true, true);

test("assistant stop reasons project only allowlisted outcomes", () => {
  for (const error of ["usage_limit_reached", "usage_not_included", "rate_limit_exceeded", "429",
    "You have hit your ChatGPT usage limit", "Insufficient quota"]) {
    assert.deepEqual(assistant("a", "error", "", error), { id: "a", role: "assistant", text: "", outcome: "limit" });
  }
  assert.deepEqual(assistant("a", "error", "partial", "private server 500"),
    { id: "a", role: "assistant", text: "partial", outcome: "error" });
  assert.equal(assistant("a", "length", "partial")?.outcome, "truncated");
  assert.equal(assistant("a", "aborted")?.outcome, "aborted");
  assert.equal(assistant("a", "toolUse"), undefined);
  assert.equal(toMessage("a", { role: "assistant", stopReason: "error", errorMessage: "private" }), undefined);
  assert.deepEqual(toMessage("a", { role: "user", content: "literal", stopReason: "aborted" }, true, true, true),
    user("a", "literal"));
});

test("work labels are bounded single lines and file targets contain only safe basenames", () => {
  const forbidden = "\x1b\u0085\u200d\ud800\u2028\u2029";
  assert.equal(activityLabel(`one${forbidden}two`), "one two");
  assert.equal(activityLabel("x".repeat(127) + "😀"), "x".repeat(127));
  for (const name of ["read", "edit", "write"]) {
    assert.equal(fileToolTarget(name, { path: "@/private/safe name.ts" }), "safe name.ts");
  }
  for (const path of [".", "../..", "/private/", "/private/secret\nname", "https://example.test/secret",
    "private\\name.txt", "x".repeat(129), "$(private)", null]) {
    assert.equal(fileToolTarget("read", { path }), undefined);
  }
  assert.equal(fileToolTarget("bash", { path: "/private/safe.ts" }), undefined);
});

test("subagent snapshots keep active rows and recent terminal rows across polls", () => {
  const records = [
    { id: "old", type: "builder", status: "completed", completedAt: 1, toolUses: 0 },
    { id: "live", type: "review\u200der", status: "running", description: "😀".repeat(81), toolUses: 1_000_000,
      result: "child-transcript", error: "raw-error", outputFile: "/private/transcript.jsonl" },
    { id: "live", type: "duplicate", status: "error", completedAt: 10_000 },
    { id: "queued", type: "scout", status: "queued", toolUses: 1.5 },
    { id: "stopped", type: "scout", status: "aborted", completedAt: 100 },
    { id: "failed", type: "x".repeat(129), status: "error", completedAt: 99, toolUses: 1_000_001 },
    { id: "bad\u2028id", type: "scout", status: "running" },
    { id: "x".repeat(129), type: "scout", status: "queued" },
    ...Array.from({ length: 15 }, (_, i) => ({ id: `row-${i}`, type: "builder", status: "completed", completedAt: i + 2 })),
  ];
  const service = { listAgents: () => records };
  const { read } = fixture([], service);
  const rows = read(true).work?.subagents;
  assert.equal(rows?.length, 12);
  assert.deepEqual(rows?.slice(0, 5), [
    { id: "live", type: "review er", state: "running", task: "😀".repeat(80), toolUses: 1_000_000 },
    { id: "queued", type: "scout", state: "queued" },
    { id: "stopped", type: "scout", state: "stopped" },
    { id: "failed", type: "x".repeat(128), state: "failed" },
    { id: "row-14", type: "builder", state: "completed" },
  ]);
  assert.deepEqual(read(true).work?.subagents, rows);
  records.splice(2, 1); // The real provider keys records by ID.
  records[1].status = "completed";
  records[1].completedAt = 101;
  assert.equal(read(true).work?.subagents?.[1].id, "live");
  assert.equal(read(true).work?.subagents?.[1].state, "completed");
  assert.equal(fixture([], undefined).read(true).work?.subagents, undefined);
  assert.equal(fixture([], { listAgents: () => { throw new Error("private"); } }).read(true).work?.subagents, undefined);
  assert.deepEqual(fixture([], { listAgents: () => [] }).read(true).work?.subagents, []);
});

test("subagent budgets omit invalid counters and keep valid bounds", () => {
  const cases: { turnBudget: { used?: unknown; maxTurns?: unknown } | null; turnsUsed?: number; turnLimit?: number }[] = [
    { turnBudget: { used: 0 }, turnsUsed: 0 },
    { turnBudget: { used: 0, maxTurns: 1 }, turnsUsed: 0, turnLimit: 1 },
    { turnBudget: { used: 1_000_000, maxTurns: 1_000_000 }, turnsUsed: 1_000_000, turnLimit: 1_000_000 },
    { turnBudget: { used: 3, maxTurns: 2 } },
    { turnBudget: { maxTurns: 3 } },
    { turnBudget: null },
    ...[-1, 1.5, 1_000_001, "2", NaN, Infinity, null].map((used) => ({ turnBudget: { used, maxTurns: 3 } })),
    ...[0, -1, 2.5, 1_000_001, "3", NaN, Infinity, null].map((maxTurns) => ({ turnBudget: { used: 1, maxTurns } })),
  ];
  for (const { turnBudget, ...expected } of cases) {
    const record = { id: "live", type: "builder", status: "running", turnBudget };
    const { read } = fixture([], { listAgents: () => [record] });
    assert.deepEqual(read(true, true).work?.subagents, [
      { id: "live", type: "builder", state: "running", ...expected },
    ]);
  }
});

test("snapshot preserves the legacy byte and count selection before adding outcome rows", () => {
  const rows = [user("new"), assistant("only", "aborted")!, assistant("partial", "length", "partial text")!, user("old")];
  const { read } = fixture(rows);
  assert.deepEqual(read().messages.map(({ id }) => id), ["old", "partial", "new"]);
  assert.deepEqual(read(true).messages, rows.toReversed());

  const fullCount = fixture([...Array.from({ length: 70 }, (_, i) => assistant(`extra-${i}`, "aborted")!),
    ...Array.from({ length: 70 }, (_, i) => user(`evidence-${i}`))]);
  const withExtras = fullCount.read(true).messages;
  assert.equal(fullCount.read().messages.length, 64);
  assert.deepEqual(withExtras.filter(({ role }) => role === "user"), fullCount.read().messages);
  assert.deepEqual(withExtras.filter(({ outcome }) => outcome).map(({ id }) => id),
    ["extra-5", "extra-4", "extra-3", "extra-2", "extra-1", "extra-0"]);

  const large = "\0".repeat(12 * 1024);
  const fullBytes = fixture([user("large1", large), assistant("extra", "error")!, user("large2", large), user("large3", large),
    user("does-not-fit", large), user("older-evidence")]);
  const rich = fullBytes.read(true);
  assert.deepEqual(rich.messages.filter(({ role }) => role === "user"), fullBytes.read().messages);
  assert.deepEqual(rich.messages.map(({ id }) => id), ["large3", "large2", "extra", "large1"]);
  assert.ok(Buffer.byteLength(JSON.stringify({ ...rich, inputEnabled: false }) + "\n") <= RESPONSE_LIMIT);
});

test("textless outcomes take priority over work when little byte budget remains", () => {
  const evidence = [1, 2, 3].map((id) => user(`evidence-${id}`, "\0".repeat(12 * 1024)));
  const padding = user("padding", "");
  const { read } = fixture([assistant("limit", "error", "", "429")!, ...evidence, padding]);
  const legacy = read();
  const baseBytes = Buffer.byteLength(JSON.stringify({ ...legacy, inputEnabled: false }) + "\n") + 1;
  const room = RESPONSE_LIMIT - baseBytes - 65;
  padding.text = "\0".repeat(Math.floor(room / 6)) + "x".repeat(room % 6);
  const rich = read(true);
  assert.equal(rich.messages.at(-1)?.outcome, "limit");
  assert.deepEqual(rich.messages.slice(0, -1), read().messages);
  assert.equal(rich.work, undefined);
  assert.ok(Buffer.byteLength(JSON.stringify({ ...rich, inputEnabled: false }) + "\n") <= RESPONSE_LIMIT);
});

test("Unix read emits work and subagent signals only for their boolean true opt-ins", async () => {
  const directory = await mkdtemp(join(tmpdir(), "glowkin-chat-activity-"));
  const exhausted = { used: 3, maxTurns: 3, phase: "exhausted" };
  const question = "private question";
  const records = [
    { id: "queued", status: "queued", turnBudget: exhausted, pendingQuestion: question },
    { id: "limit", status: "aborted", turnBudget: exhausted },
    { id: "abort", status: "aborted", error: "private error: turn limit" },
    { id: "cancel", status: "stopped", turnBudget: exhausted },
    { id: "error", status: "error", pendingQuestion: question },
    { id: "ask", status: "completed", pendingQuestion: question, result: "private result", outputFile: "/private/child.jsonl" },
    { id: "refused", status: "completed", pendingQuestion: question, resumeRefusal: "private refusal" },
    { id: "blank", status: "completed", pendingQuestion: " \n\t " },
    { id: "malformed", status: "completed", pendingQuestion: { text: question } },
  ].map((record) => ({ type: "builder", ...record }));
  const { chat } = fixture([assistant("limit", "error", "", "insufficient_quota: private details")!, user("sent")],
    { listAgents: () => records });
  const close = await openEndpoint(directory, instanceId, async (request) => {
    if (request.op === "read") return chat.handle(request);
    return { status: "unavailable" };
  });
  try {
    assert.ok(close);
    const exchange = (includeActivity?: unknown, includeSubagentSignals?: unknown) => new Promise<string>((resolve, reject) => {
      const client = createConnection(join(directory, `${instanceId}.sock`), () => {
        client.end(JSON.stringify({ ...request, includeActivity, includeSubagentSignals }) + "\n");
      });
      let reply = "";
      client.setEncoding("utf8").on("data", (text) => { reply += text; });
      client.on("end", () => resolve(reply));
      client.on("error", reject);
    });
    const legacy = JSON.parse(await exchange());
    for (const flag of [undefined, false, "true", 1, null]) {
      assert.deepEqual(JSON.parse(await exchange(flag, true)), legacy);
    }
    assert.equal(Object.hasOwn(legacy, "work"), false);
    assert.deepEqual(legacy.messages, [user("sent")]);
    const activityOnly = JSON.parse(await exchange(true));
    for (const flag of [false, "true", 1, null]) {
      assert.deepEqual(JSON.parse(await exchange(true, flag)), activityOnly);
    }
    const rows = [
      { id: "queued", type: "builder", state: "queued" },
      { id: "limit", type: "builder", state: "stopped" },
      { id: "abort", type: "builder", state: "stopped" },
      { id: "cancel", type: "builder", state: "stopped" },
      { id: "error", type: "builder", state: "failed" },
      { id: "ask", type: "builder", state: "completed" },
      { id: "refused", type: "builder", state: "completed" },
      { id: "blank", type: "builder", state: "completed" },
      { id: "malformed", type: "builder", state: "completed" },
    ];
    assert.deepEqual(activityOnly.work, { tool: { name: "edit", target: "source.ts" }, promptTitle: "Confirm edit", subagents: rows });
    assert.deepEqual(activityOnly.messages, [user("sent"), { id: "limit", role: "assistant", text: "", outcome: "limit" }]);
    assert.equal(activityOnly.sendEpoch, legacy.sendEpoch);
    assert.equal(activityOnly.draftRevision, legacy.draftRevision);

    const response = await exchange(true, true);
    assert.deepEqual(JSON.parse(response), {
      ...activityOnly,
      work: { ...activityOnly.work, subagents: [
        rows[0],
        { ...rows[1], stopReason: "turnLimit", turnsUsed: 3, turnLimit: 3 },
        rows[2],
        { ...rows[3], stopReason: "cancelled", turnsUsed: 3, turnLimit: 3 },
        { ...rows[4], stopReason: "failed" },
        { ...rows[5], waitingForAnswer: true },
        ...rows.slice(6),
      ] },
    });
    assert.doesNotMatch(response, /private|insufficient_quota/);
  } finally {
    close?.();
    await rm(directory, { recursive: true, force: true });
  }
});
