import { randomBytes } from "node:crypto";

export const REQUEST_LIMIT = 128 * 1024;
export const RESPONSE_LIMIT = 256 * 1024;
const DRAFT_LIMIT = 16 * 1024;
const HISTORY_LIMIT = 64;
const TEXT_LIMIT = 12 * 1024; // UTF-16 code units, before the wire byte limit.
const INVALID_DRAFT = /[\x00-\x08\x0b-\x1f\x7f-\x9f\u2028\u2029\p{Cs}]/u;

export interface Target {
  sessionId: string;
  generation: string;
  windowId: string;
  paneId: string;
}

export type Request = Target & { instanceId: string } & (
  | { op: "read"; includeSend?: true }
  | { op: "subscribe" }
  | ({ op: "edit"; includeRevision?: true } & DraftMutation)
  | ({ op: "send" } & DraftMutation)
);

type DraftMutation = { draftRevision: string; text: string };

export interface Message {
  id: string;
  role: "user" | "assistant" | "tool";
  text: string;
  tool?: string;
  textComplete?: false;
}

export type Activity = "idle" | "working" | "compacting" | "respond_on_pc";

export interface DraftFrame {
  instanceId: string;
  draftRevision: string;
  editable: boolean;
  sendable: boolean;
  draft?: string | null;
}

export type Reply = { status: "ok"; draftRevision: string } | { status: "ok" | "conflict" | "blocked" | "unavailable" } | {
  status: "ok";
  instanceId: string;
  draftRevision: string;
  sendEpoch?: string;
  draft: string | null;
  messages: Message[];
  subagents: string[] | null;
  activity: Activity;
  queued: boolean;
};

export const INSTANCE_ID = /^[a-f0-9]{32}$/;
export const SESSION_ID = /^\$[0-9]{1,10}$/;
export const WINDOW_ID = /^@[0-9]{1,10}$/;
export const PANE_ID = /^%[0-9]{1,10}$/;
export const GENERATION = /^[1-9][0-9]{0,9}-[1-9][0-9]{0,19}$/;

function matches(value: unknown, re: RegExp): value is string {
  return typeof value === "string" && re.test(value);
}

export function supportsDraft(value: unknown): value is string {
  return typeof value === "string" && value.length <= DRAFT_LIMIT &&
    Buffer.byteLength(value) <= DRAFT_LIMIT && !INVALID_DRAFT.test(value);
}

export function parseRequest(line: Uint8Array): Request | undefined {
  if (line.byteLength + 1 > REQUEST_LIMIT) return;
  try {
    const value = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(line));
    if (!value || typeof value !== "object") return;
    const { sessionId, generation, windowId, paneId, instanceId } = value;
    if (!matches(sessionId, SESSION_ID) || !matches(generation, GENERATION) ||
      !matches(windowId, WINDOW_ID) || !matches(paneId, PANE_ID) || !matches(instanceId, INSTANCE_ID)) return;
    const target = { sessionId, generation, windowId, paneId, instanceId };
    if (value.op === "read") {
      // Older bridges reject unknown reply fields, so only opt-in reads get them.
      return value.includeSend === true ? { ...target, op: "read", includeSend: true } : { ...target, op: "read" };
    }
    if (value.op === "subscribe") return { ...target, op: "subscribe" };
    if ((value.op === "edit" || value.op === "send") &&
      matches(value.draftRevision, INSTANCE_ID) && supportsDraft(value.text)) {
      const mutation = { ...target, draftRevision: value.draftRevision, text: value.text };
      return value.op === "send" ? { ...mutation, op: "send" } :
        { ...mutation, op: "edit", ...(value.includeRevision === true ? { includeRevision: true } : {}) };
    }
  } catch {
    // Don't report untrusted input in any diagnostics.
  }
}

export function sameTarget(a: Target, b: Target): boolean {
  return a.sessionId === b.sessionId && a.generation === b.generation &&
    a.windowId === b.windowId && a.paneId === b.paneId;
}

export function nonce(): string {
  return randomBytes(16).toString("hex");
}

export interface ChatPort {
  getDraft(): string | null;
  setDraft(text: string): void;
  send(text: string): void;
  activity(): Activity;
  queued(): boolean;
  history(includeSend: boolean): Iterable<Message>; // Newest first.
  subagents(): string[] | null;
}

export function createChat(instanceId: string, target: Target, pi: ChatPort) {
  let draftRevision = nonce();
  let sendEpoch = nonce();
  let lastDraft: string | null | undefined;
  function invalidate() {
    draftRevision = nonce();
  }

  function resetHistory() {
    sendEpoch = nonce();
    invalidate();
  }

  function readDraft() {
    const candidate = pi.getDraft();
    const draft = supportsDraft(candidate) ? candidate : null;
    if (draft !== lastDraft) {
      lastDraft = draft;
      invalidate();
    }
    return draft;
  }

  function draftFrame(): Required<DraftFrame> {
    const draft = readDraft();
    const activity = pi.activity();
    return { instanceId, draftRevision, draft,
      editable: draft !== null && (activity === "idle" || activity === "working"),
      sendable: !!draft?.trim() && activity === "idle" && !pi.queued(),
    };
  }

  function handle(request: Exclude<Request, { op: "subscribe" }>): Reply {
    if (request.instanceId !== instanceId || !sameTarget(target, request)) {
      return { status: request.op === "send" ? "conflict" : "unavailable" };
    }
    const activity = pi.activity();
    const draft = readDraft();
    if (request.op === "send") {
      if (activity !== "idle" || pi.queued() || draft === null || !request.text.trim()) {
        return { status: "blocked" };
      }
      if (request.draftRevision !== draftRevision || request.text !== draft) return { status: "conflict" };
      // Consume the revision before the fire-and-forget handoff. Pi can still
      // report idle while preflight is running. Never clear from a later callback.
      invalidate();
      const consumed = draftRevision;
      pi.send(draft);
      if (draftRevision === consumed && pi.getDraft() === draft) {
        pi.setDraft("");
        lastDraft = "";
      }
      return { status: "ok" };
    }
    if (request.op === "edit") {
      if (activity === "compacting" || activity === "respond_on_pc" || draft === null || !supportsDraft(request.text)) {
        return { status: "blocked" };
      }
      if (request.draftRevision !== draftRevision) return { status: "conflict" };
      // Nothing asynchronous may run between reading the editor and setting it.
      // Invalidate first even if an editor implementation should throw.
      invalidate();
      if (request.text !== draft) pi.setDraft(request.text);
      lastDraft = request.text;
      return request.includeRevision ? { status: "ok", draftRevision } : { status: "ok" };
    }

    const includeSend = request.includeSend === true;
    const reply = {
      status: "ok" as const, instanceId, draftRevision, draft, activity,
      ...(includeSend ? { sendEpoch } : {}),
      queued: pi.queued(), subagents: pi.subagents(), messages: [] as Message[],
    };
    // Leave room for the bridge's HTTP-only capability on opted-in reads.
    const httpOverhead = includeSend ? Buffer.byteLength(',"inputEnabled":false') : 0;
    let remaining = RESPONSE_LIMIT - Buffer.byteLength(JSON.stringify(reply)) - httpOverhead - 1;
    for (const message of pi.history(includeSend)) {
      remaining -= Buffer.byteLength(JSON.stringify(message)) + 1;
      if (remaining < 0) break;
      reply.messages.push(message);
      if (reply.messages.length === HISTORY_LIMIT) break;
    }
    reply.messages.reverse();
    return reply;
  }
  return { handle, invalidate, resetHistory, draftFrame };
}

export function boundedText(text: string, limit = TEXT_LIMIT): string {
  return text.slice(0, limit).replace(/\p{Cs}/gu, "\ufffd") + (text.length > limit ? "\n[Truncated]" : "");
}

export function toMessage(id: string, message: { role: string; content?: unknown; toolName?: string }, includeSend = false): Message | undefined {
  const role = message.role === "toolResult" ? "tool" : message.role;
  if (role !== "user" && role !== "assistant" && role !== "tool") return;
  const confirmable = includeSend && role === "user";
  const limit = confirmable ? DRAFT_LIMIT : TEXT_LIMIT;
  let incomplete = false;
  function project(value: string, remaining: number) {
    if (confirmable && (value.length > remaining || /\p{Cs}/u.test(value))) incomplete = true;
    return boundedText(value, remaining);
  }
  let text = "";
  if (typeof message.content === "string") {
    text = project(message.content, limit);
  } else if (Array.isArray(message.content)) {
    for (const block of message.content) {
      if (block?.type !== "text" || typeof block.text !== "string" || block.text.length === 0) continue;
      if (confirmable && text.length >= limit) {
        if (!incomplete) text += "\n[Truncated]";
        incomplete = true;
        break;
      }
      if (text) text += "\n";
      text += project(block.text, Math.max(0, limit - text.length));
      if (text.length > limit || (!confirmable && text.length === limit)) break;
    }
  }
  if (!text && role !== "tool") return;
  if (role === "tool") return { id, role, text, tool: boundedText(message.toolName ?? "", 128) };
  return incomplete ? { id, role, text, textComplete: false } : { id, role, text };
}
