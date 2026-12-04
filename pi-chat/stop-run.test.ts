import { strict as assert } from "node:assert";
import { test } from "node:test";
import { createChat, parseRequest, type Activity } from "./chat.ts";

const target = { sessionId: "$1", generation: "123-456", windowId: "@2", paneId: "%3" };
const instanceId = "a".repeat(32);
const read = { ...target, instanceId, op: "read" as const };
const stop = { ...target, instanceId, op: "stopRun" as const, stopRevision: "b".repeat(32) };
const parse = (request: object) => parseRequest(Buffer.from(JSON.stringify(request)));

test("stop requests require the exact fields and opt-in is boolean true", () => {
  assert.deepEqual(parse(stop), stop);
  for (const change of [
    { op: "stoprun" }, { paneId: undefined }, { instanceId: "bad" }, { extra: true },
    ...[undefined, null, 123, "b".repeat(31), "b".repeat(33), "B".repeat(32), `${stop.stopRevision}\n`]
      .map((stopRevision) => ({ stopRevision })),
  ]) assert.equal(parse({ ...stop, ...change }), undefined);
  assert.deepEqual(parse({ ...read, includeStop: true }), { ...read, includeStop: true });
  for (const includeStop of [undefined, false, 1, "true"]) {
    assert.deepEqual(parse({ ...read, includeStop }), read);
  }
});

function fixture() {
  const state = { activity: "working" as Activity, focused: true, onEscape: () => {} };
  let calls = 0;
  const chat = createChat(instanceId, target, {
    getDraft: () => "PC draft",
    setDraft: () => assert.fail("Stop wrote the draft"),
    send: () => assert.fail("Stop sent a message"),
    activity: () => state.activity,
    queued: () => true,
    history: () => [],
    subagents: () => ({ running: null }),
    getStopHandler: () => state.focused ? () => { calls++; state.onEscape(); } : undefined,
  });
  return {
    state,
    setRunActive: chat.setRunActive,
    calls: () => calls,
    read: (includeStop?: true) => {
      const reply = chat.handle({ ...read, includeStop });
      assert.ok(reply.status === "ok" && "messages" in reply);
      return reply;
    },
    stop: (stopRevision: string, change?: Partial<typeof stop>) => chat.handle({ ...stop, stopRevision, ...change }),
  };
}

test("Stop is opt-in and admission rechecks the target, working activity and editor", () => {
  const f = fixture();
  assert.ok(!("stopRevision" in f.read(true))); // Working preflight is not a run yet.
  f.setRunActive(true);
  assert.ok(!("stopRevision" in f.read()));
  const { stopRevision } = f.read(true);
  assert.ok(stopRevision);
  assert.match(stopRevision, /^[a-f0-9]{32}$/);
  for (const change of [
    { sessionId: "$9" }, { generation: "123-457" }, { windowId: "@9" }, { paneId: "%9" }, { instanceId: "c".repeat(32) },
  ]) assert.deepEqual(f.stop(stopRevision, change), { status: "conflict" });
  for (const activity of ["idle", "compacting", "respond_on_pc"] as const) {
    f.state.activity = activity;
    assert.ok(!("stopRevision" in f.read(true)));
    assert.deepEqual(f.stop(stopRevision), { status: "blocked" });
  }
  f.state.activity = "working";
  f.state.focused = false;
  assert.ok(!("stopRevision" in f.read(true)));
  assert.deepEqual(f.stop(stopRevision), { status: "blocked" });
  assert.equal(f.calls(), 0);
  f.state.focused = true;
  assert.equal(f.read(true).stopRevision, stopRevision);
  assert.deepEqual(f.stop(stopRevision), { status: "ok" });
  assert.deepEqual(f.stop(stopRevision), { status: "conflict" });
  assert.ok(!("stopRevision" in f.read(true)));
  assert.equal(f.calls(), 1);
});

test("Stop consumes before Escape, rejects reentrant duplicates, and propagates an uncertain handoff", () => {
  const f = fixture();
  f.setRunActive(true);
  const { stopRevision } = f.read(true);
  assert.ok(stopRevision);
  f.state.onEscape = () => {
    assert.deepEqual(f.stop(stopRevision), { status: "conflict" });
    assert.ok(!("stopRevision" in f.read(true)));
    throw new Error("Escape outcome unknown");
  };
  assert.throws(() => f.stop(stopRevision), /Escape outcome unknown/);
  assert.deepEqual(f.stop(stopRevision), { status: "conflict" });
  assert.equal(f.calls(), 1);
});

test("an unused token cannot stop a later run even without an intervening idle read", () => {
  const f = fixture();
  f.setRunActive(true);
  const previous = f.read(true).stopRevision;
  assert.ok(previous);
  f.setRunActive(false);
  assert.ok(!("stopRevision" in f.read(true)));
  assert.deepEqual(f.stop(previous), { status: "conflict" });
  f.setRunActive(true);
  assert.deepEqual(f.stop(previous), { status: "conflict" });
  const next = f.read(true).stopRevision;
  assert.ok(next);
  assert.notEqual(next, previous);
  assert.equal(f.calls(), 0);
  assert.deepEqual(f.stop(next), { status: "ok" });
  assert.equal(f.calls(), 1);
});
