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
  | { op: "read"; includeSend?: true; includeDetails?: true; includeSignalSource?: true; includeStop?: true }
  | { op: "subscribe" }
  | ({ op: "edit"; includeRevision?: true } & DraftMutation)
  | ({ op: "send" } & DraftMutation)
  | { op: "listCommands" }
  | { op: "runCommand"; commandRevision: string; name: string; arguments: string }
  | { op: "newSession" }
  | { op: "stopRun"; stopRevision: string }
);

type DraftMutation = { draftRevision: string; text: string };
type CommandKind = "prompt" | "skill";
type CommandInfo = { name: string; kind: CommandKind; description: string };
type CatalogCommand = { name: string; source: CommandKind | "extension"; description?: string };

export interface Message {
  id: string;
  role: "user" | "assistant" | "tool";
  text: string;
  tool?: string;
  textComplete?: false;
  toolState?: Exclude<ToolState, "running">;
}

export type ToolState = "running" | "finished" | "failed";
export interface ToolRun {
  id: string;
  tool: string;
  state: ToolState;
}

export type Activity = "idle" | "working" | "compacting" | "respond_on_pc";

export interface DraftFrame {
  instanceId: string;
  draftRevision: string;
  editable: boolean;
  sendable: boolean;
  draft?: string | null;
}

export type Reply = { status: "ok"; draftRevision: string } | { status: "ok" | "conflict" | "blocked" | "unavailable" } |
  { status: "ok"; commandRevision: string; commands: CommandInfo[] } | {
  status: "ok";
  instanceId: string;
  draftRevision: string;
  sendEpoch?: string;
  stopRevision?: string;
  draft: string | null;
  messages: Message[];
  subagents: string[] | null;
  activity: Activity;
  queued: boolean;
  model?: string;
  toolRuns?: ToolRun[];
  signalSource?: string;
};

export const INSTANCE_ID = /^[a-f0-9]{32}$/;
export const SESSION_ID = /^\$[0-9]{1,10}$/;
export const WINDOW_ID = /^@[0-9]{1,10}$/;
export const PANE_ID = /^%[0-9]{1,10}$/;
export const GENERATION = /^[1-9][0-9]{0,9}-[1-9][0-9]{0,19}$/;
const COMMAND_NAME = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/;
// Pi 1.7's built-in TUI names (including hidden ones). getCommands() does not
// expose these, but a prompt template can otherwise reuse one of their names.
const BUILTIN_COMMANDS = new Set([
  "settings", "model", "tree", "thinking", "scoped-models", "export", "import", "share", "bug", "copy",
  "name", "session", "changelog", "hotkeys", "fork", "clone", "trust", "login", "logout", "new", "compact",
  "resume", "reload", "quit", "debug", "arminsayshi", "dementedelves",
]);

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
      return {
        ...target, op: "read",
        ...(value.includeSend === true ? { includeSend: true } : {}),
        ...(value.includeDetails === true ? { includeDetails: true } : {}),
        ...(value.includeSignalSource === true ? { includeSignalSource: true } : {}),
        ...(value.includeStop === true ? { includeStop: true } : {}),
      };
    }
    if (value.op === "subscribe") return { ...target, op: "subscribe" };
    if (value.op === "listCommands") return { ...target, op: "listCommands" };
    if (value.op === "newSession" && Object.keys(value).length === 6) return { ...target, op: "newSession" };
    if (value.op === "stopRun" && Object.keys(value).length === 7 && matches(value.stopRevision, INSTANCE_ID)) {
      return { ...target, op: "stopRun", stopRevision: value.stopRevision };
    }
    if (value.op === "runCommand" && matches(value.commandRevision, INSTANCE_ID) &&
      matches(value.name, COMMAND_NAME) && supportsDraft(value.arguments)) {
      return { ...target, op: "runCommand", commandRevision: value.commandRevision, name: value.name, arguments: value.arguments };
    }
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
  history(includeSend: boolean, includeDetails: boolean): Iterable<Message>; // Newest first.
  subagents(): string[] | null;
  details?(): { model?: string; toolRuns?: ToolRun[] };
  signalSource?(): string | undefined;
  getStopHandler?(): (() => void) | undefined;
  commands?: {
    getCommands(): CatalogCommand[];
    editorBlocked(): boolean;
    sendUserMessage(text: string, options: { expandPromptTemplates: true }): void;
  };
}

function availableCommands(catalog: CatalogCommand[]) {
  const shadowed = new Set(catalog.filter(({ source }) => source === "extension").map(({ name }) => name));
  const available = new Map<string, CatalogCommand & { source: CommandKind }>();
  for (const { name, source, description } of catalog) {
    if ((source !== "prompt" && source !== "skill") || !COMMAND_NAME.test(name) ||
      shadowed.has(name) || BUILTIN_COMMANDS.has(name)) continue;
    // Pi tries skills before templates with the same invocation name.
    const previous = available.get(name);
    if (!previous || (source === "skill" && previous.source === "prompt")) {
      available.set(name, { name, source, description });
    }
  }
  return available;
}

function commandDescription(description = ""): string {
  const cleaned = description.replace(/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]+/gu, " ").trim();
  let result = "";
  let bytes = 0;
  for (const character of cleaned) {
    bytes += Buffer.byteLength(character);
    if (bytes > 512) break;
    result += character;
  }
  return result;
}

export function createChat(instanceId: string, target: Target, pi: ChatPort) {
  let draftRevision = nonce();
  let commandRevision = nonce();
  let sendEpoch = nonce();
  let stopRevision: string | undefined;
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

  function handle(request: Exclude<Request, { op: "subscribe" | "newSession" }>): Reply {
    const command = request.op === "listCommands" || request.op === "runCommand";
    if (request.instanceId !== instanceId || !sameTarget(target, request)) {
      return { status: command || request.op === "send" || request.op === "stopRun" ? "conflict" : "unavailable" };
    }
    if (request.op === "stopRun") {
      if (!pi.getStopHandler) return { status: "unavailable" };
      if (request.stopRevision !== stopRevision) return { status: "conflict" };
      const stop = pi.activity() === "working" ? pi.getStopHandler() : undefined;
      if (!stop) return { status: "blocked" };
      // Consume before invoking Pi, even if the native handler throws.
      stopRevision = undefined;
      stop();
      return { status: "ok" };
    }
    if (command) {
      const port = pi.commands;
      if (!port) return { status: "unavailable" };
      if (request.op === "listCommands") {
        const commands = Array.from(availableCommands(port.getCommands()).values()).slice(0, 128)
          .map(({ name, source, description }) => ({ name, kind: source, description: commandDescription(description) }));
        return { status: "ok", commandRevision, commands };
      }
      if (request.commandRevision !== commandRevision) return { status: "conflict" };
      if (pi.activity() !== "idle" || pi.queued() || port.editorBlocked()) return { status: "blocked" };
      if (!availableCommands(port.getCommands()).has(request.name)) return { status: "conflict" };
      // Consume before calling Pi. No draft access or queue delivery, and no
      // retry: the void API does not acknowledge asynchronous preflight.
      commandRevision = nonce();
      const suffix = request.arguments ? ` ${request.arguments}` : "";
      port.sendUserMessage(`/${request.name}${suffix}`, { expandPromptTemplates: true });
      return { status: "ok" };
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
    const includeDetails = request.includeDetails === true;
    const reply: Extract<Reply, { messages: Message[] }> = {
      status: "ok", instanceId, draftRevision, draft, activity,
      ...(includeSend ? { sendEpoch } : {}),
      ...(request.includeStop && activity === "working" && stopRevision && pi.getStopHandler?.() ? { stopRevision } : {}),
      queued: pi.queued(), subagents: pi.subagents(), messages: [],
    };
    // Leave room for the bridge's HTTP-only capability on opted-in reads.
    const httpOverhead = includeSend ? Buffer.byteLength(',"inputEnabled":false') : 0;
    let remaining = RESPONSE_LIMIT - Buffer.byteLength(JSON.stringify(reply)) - httpOverhead - 1;
    const outcomes: [Message, NonNullable<Message["toolState"]>][] = [];
    for (const message of pi.history(includeSend, includeDetails)) {
      const { toolState, ...plain } = message;
      const bytes = Buffer.byteLength(JSON.stringify(plain)) + 1;
      if (bytes > remaining) break;
      remaining -= bytes;
      reply.messages.push(plain);
      if (includeDetails && toolState) outcomes.push([plain, toolState]);
      if (reply.messages.length === HISTORY_LIMIT) break;
    }
    // Optional chrome must not displace messages that can confirm a send.
    const details = includeDetails ? pi.details?.() : undefined;
    if (details) {
      const bytes = Buffer.byteLength(JSON.stringify(details)) - 1;
      if (bytes <= remaining) {
        remaining -= bytes;
        Object.assign(reply, details);
      }
    }
    for (const [message, toolState] of outcomes) {
      const bytes = Buffer.byteLength(JSON.stringify({ toolState })) - 1;
      if (bytes > remaining) break;
      remaining -= bytes;
      message.toolState = toolState;
    }
    const signalSource = request.includeSignalSource ? pi.signalSource?.() : undefined;
    if (signalSource && INSTANCE_ID.test(signalSource) &&
      Buffer.byteLength(JSON.stringify({ signalSource })) - 1 <= remaining) reply.signalSource = signalSource;
    reply.messages.reverse();
    return reply;
  }
  return {
    handle, invalidate, resetHistory, draftFrame,
    setRunActive: (active: boolean) => { stopRevision = active ? nonce() : undefined; },
  };
}

export function boundedText(text: string, limit = TEXT_LIMIT): string {
  return text.slice(0, limit).replace(/\p{Cs}/gu, "\ufffd") + (text.length > limit ? "\n[Truncated]" : "");
}

export function toMessage(
  id: string,
  message: { role: string; content?: unknown; toolName?: string; isError?: boolean },
  includeSend = false,
  includeDetails = false,
): Message | undefined {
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
  if (role === "tool") {
    const toolState = includeDetails && message.role === "toolResult" && typeof message.isError === "boolean"
      ? toolOutcome(message.isError) : undefined;
    return { id, role, text, tool: boundedText(message.toolName ?? "", 128), ...(toolState ? { toolState } : {}) };
  }
  return incomplete ? { id, role, text, textComplete: false } : { id, role, text };
}

export function toolOutcome(isError: boolean): Exclude<ToolState, "running"> {
  return isError ? "failed" : "finished";
}
