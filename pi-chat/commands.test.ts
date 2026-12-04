import { strict as assert } from "node:assert";
import { test } from "node:test";
import { createChat, parseRequest, RESPONSE_LIMIT, type Activity, type ChatPort } from "./chat.ts";

const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3" };
const instanceId = "a".repeat(32);
const list = { ...target, instanceId, op: "listCommands" as const };
const run = { ...target, instanceId, op: "runCommand" as const, commandRevision: "b".repeat(32), name: "review", arguments: "" };
const parse = (request: object) => parseRequest(Buffer.from(JSON.stringify(request)));

test("command requests use exact op casing, token and name syntax, and draft text encoding", () => {
  assert.deepEqual(parse(list), list);
  assert.deepEqual(parse(run), run);
  const withArgs = { ...run, name: "skill:Review_1.2-a", arguments: "\t\n" + "😀".repeat(4095) + "ab" };
  assert.deepEqual(parse(withArgs), withArgs);
  for (const change of [
    { op: "listcommands" }, { op: "run_command" }, { op: "runcommand" },
    { commandRevision: undefined }, { commandRevision: "B".repeat(32) }, { commandRevision: "b".repeat(31) },
    ...["", "/review", ".review", "réview", "review ", "review\n", "a".repeat(129)].map((name) => ({ name })),
    ...[undefined, null, 0, `${withArgs.arguments}a`, "\r", "\x1b", "\u2028", "\ud800"].map((arguments_) => ({ arguments: arguments_ })),
  ]) assert.equal(parse({ ...run, ...change }), undefined);
  assert.equal(parse({ ...list, instanceId: "bad" }), undefined);
});

function fixture() {
  type CommandPort = NonNullable<ChatPort["commands"]>;
  const state = {
    activity: "idle" as Activity,
    queued: false,
    editorBlocked: false,
    catalog: [{ name: "review", source: "prompt" }] as ReturnType<CommandPort["getCommands"]>,
    onHandoff: () => {},
  };
  const handoffs: Parameters<CommandPort["sendUserMessage"]>[] = [];
  const chat = createChat(instanceId, target, {
    getDraft: () => assert.fail("command accessed the draft"),
    setDraft: () => assert.fail("command wrote the draft"),
    send: () => assert.fail("command used literal Send"),
    activity: () => state.activity,
    queued: () => state.queued,
    history: () => [],
    subagents: () => ({ running: null }),
    commands: {
      getCommands: () => state.catalog,
      editorBlocked: () => state.editorBlocked,
      sendUserMessage: (...args) => { handoffs.push(args); state.onHandoff(); },
    },
  });
  return {
    chat, state, handoffs,
    list: () => {
      const reply = chat.handle(list);
      assert.ok(reply.status === "ok" && "commands" in reply);
      return reply;
    },
    run: (commandRevision: string, change?: Partial<typeof run>) => chat.handle({ ...run, commandRevision, ...change }),
  };
}

test("command list exposes only bounded metadata for exact, unshadowed prompts and skills", () => {
  const f = fixture();
  f.state.catalog = [
    { name: "review", source: "prompt" },
    { name: "skill:chosen", source: "prompt", description: "not the invoked command" },
    { name: "skill:chosen", source: "skill", description: " A\r\n\x1b\u2028\u2029\u200e\ud800B " },
    { name: "skill:shadow", source: "skill" }, { name: "shadow:2", source: "prompt" },
    { name: "new", source: "prompt" }, { name: "debug", source: "prompt" },
    { name: "invalid name", source: "prompt" },
    { name: "shadow:2", source: "extension" }, { name: "skill:shadow", source: "extension" },
    { name: "extension-only", source: "extension" },
    { name: "bytes", source: "prompt", description: `a${"😀".repeat(128)}` },
  ];
  const reply = f.list();
  assert.deepEqual(reply.commands, [
    { name: "review", kind: "prompt", description: "" },
    { name: "skill:chosen", kind: "skill", description: "A B" },
    { name: "bytes", kind: "prompt", description: `a${"😀".repeat(127)}` },
  ]);
  assert.match(reply.commandRevision, /^[0-9a-f]{32}$/);
  f.chat.invalidate(); // PC draft changes do not invalidate command lists.
  f.state.catalog = [];
  assert.deepEqual(f.list(), { status: "ok", commandRevision: reply.commandRevision, commands: [] });
  f.state.catalog = Array.from({ length: 129 }, (_, i) => ({ name: `prompt-${i}`, source: "prompt", description: '"'.repeat(513) }));
  const full = f.list();
  assert.equal(full.commands.length, 128);
  assert.equal(Buffer.byteLength(full.commands[0]!.description), 512);
  assert.ok(Buffer.byteLength(JSON.stringify(full)) + 1 <= RESPONSE_LIMIT);
});

test("command admission rechecks target, idle, queue, editor and live catalog without consuming on rejection", () => {
  const f = fixture();
  const { commandRevision } = f.list();
  for (const change of [{ sessionId: "$9" }, { generation: "123-457" }, { windowId: "@9" }, { paneId: "%9" }, { instanceId: "c".repeat(32) }]) {
    assert.deepEqual(f.chat.handle({ ...list, ...change }), { status: "conflict" });
    assert.deepEqual(f.run(commandRevision, change), { status: "conflict" });
  }
  for (const activity of ["working", "compacting", "respond_on_pc"] as const) {
    f.state.activity = activity;
    assert.deepEqual(f.run(commandRevision), { status: "blocked" });
  }
  f.state.activity = "idle";
  f.state.queued = true;
  assert.deepEqual(f.run(commandRevision), { status: "blocked" });
  f.state.queued = false;
  f.state.editorBlocked = true;
  assert.deepEqual(f.run(commandRevision), { status: "blocked" });
  f.state.editorBlocked = false;
  assert.deepEqual(f.run(run.commandRevision), { status: "conflict" });
  assert.deepEqual(f.run(commandRevision, { name: "Review" }), { status: "conflict" });
  f.state.catalog.push({ name: "review", source: "extension" }, { name: "quit", source: "prompt" });
  assert.deepEqual(f.run(commandRevision), { status: "conflict" });
  assert.deepEqual(f.run(commandRevision, { name: "quit" }), { status: "conflict" });
  f.state.catalog = [];
  assert.deepEqual(f.run(commandRevision), { status: "conflict" });
  assert.deepEqual(f.handoffs, []);
  assert.equal(f.list().commandRevision, commandRevision);
});

test("command dispatch consumes before handoff, never queues, and never retries a thrown handoff", () => {
  const f = fixture();
  const { commandRevision } = f.list();
  f.state.onHandoff = () => {
    assert.deepEqual(f.run(commandRevision), { status: "conflict" });
    throw new Error("handoff outcome unknown");
  };
  assert.throws(() => f.run(commandRevision), /outcome unknown/);
  assert.deepEqual(f.run(commandRevision), { status: "conflict" });
  assert.deepEqual(f.handoffs, [["/review", { expandPromptTemplates: true }]]);

  f.state.catalog.push({ name: "skill:review", source: "skill" });
  f.state.onHandoff = () => {};
  const fresh = f.list().commandRevision;
  const args = " \tquoted \"δ\"\n/other ";
  assert.deepEqual(f.run(fresh, { name: "skill:review", arguments: args }), { status: "ok" });
  assert.notEqual(f.list().commandRevision, fresh);
  assert.deepEqual(f.run(fresh), { status: "conflict" });
  assert.deepEqual(f.handoffs.at(-1), [`/skill:review ${args}`, { expandPromptTemplates: true }]);
  assert.equal(f.handoffs.length, 2);
});
