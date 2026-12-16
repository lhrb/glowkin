import { randomBytes } from "node:crypto";
import { isAbsolute } from "node:path";
import type { SubagentSnapshot, Work } from "./activity.ts";
import type { ModelSettingsOperation, ModelSettingsSnapshot } from "./model-settings.ts";

export const REQUEST_LIMIT = 128 * 1024;
export const RESPONSE_LIMIT = 256 * 1024;
const DRAFT_LIMIT = 16 * 1024;
const HISTORY_LIMIT = 64;
const OUTCOME_ONLY_LIMIT = 6;
const TEXT_LIMIT = 12 * 1024; // UTF-16 code units, before the wire byte limit.
const INVALID_DRAFT = /[\x00-\x08\x0b-\x1f\x7f-\x9f\u2028\u2029\p{Cs}]/u;

export interface Target {
  sessionId: string;
  generation: string;
  windowId: string;
  paneId: string;
}

export type Request = Target & { instanceId: string } & (
  | { op: "read"; includeSend?: true; includeDetails?: true; includeSignalSource?: true; includeStop?: true;
      includeActivity?: true; includeSubagentSignals?: true }
  | { op: "subscribe" }
  | ({ op: "edit"; includeRevision?: true } & DraftMutation)
  | ({ op: "send" } & DraftMutation)
  | { op: "listCommands" }
  | { op: "runCommand"; commandRevision: string; name: string; arguments: string }
  | { op: "newSession" }
  | { op: "savedSessionIdentity" }
  | { op: "resumeSavedSession"; savedSessionId: string; sessionFile: string }
  | { op: "listHistory" }
  | { op: "navigateHistory"; revision: string; nodeId: string; summarize: boolean; operationId: string }
  | { op: "stopRun"; stopRevision: string }
  | ModelSettingsOperation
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
  outcome?: "limit" | "error" | "aborted" | "truncated";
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

export interface HistorySnapshot {
  status: "ok";
  revision: string;
  currentId: string | null;
  nodes: { id: string; parentId: string | null; label: string }[];
  navigation?: { id: string; state: "pending" | "succeeded" | "cancelled" | "uncertain" };
}

export type Reply = { status: "ok"; savedSessionId: string; sessionFile?: string; cwd: string } | HistorySnapshot | ModelSettingsSnapshot | { status: "ok"; draftRevision: string } | { status: "ok" | "conflict" | "blocked" | "unavailable" } |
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
  work?: Work;
};

export const INSTANCE_ID = /^[a-f0-9]{32}$/;
export const ENTRY_ID = /^[A-Za-z0-9_-]{1,64}$/;
export const SESSION_ID = /^\$[0-9]{1,10}$/;
export const WINDOW_ID = /^@[0-9]{1,10}$/;
export const PANE_ID = /^%[0-9]{1,10}$/;
export const GENERATION = /^[1-9][0-9]{0,9}-[1-9][0-9]{0,19}$/;
const SAVED_SESSION_ID = /^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,126}[A-Za-z0-9])?$/;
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

export function supportsSavedSessionId(value: unknown): value is string {
  return matches(value, SAVED_SESSION_ID);
}

export function supportsSessionPath(value: unknown): value is string {
  return typeof value === "string" && isAbsolute(value) && !/[\0\p{Cs}]/u.test(value) && Buffer.byteLength(value) <= 4096;
}

export function supportsModelIdentifier(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 256 &&
    Buffer.byteLength(value) <= 256 && !/\p{Cs}/u.test(value);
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
        ...(value.includeActivity === true ? { includeActivity: true } : {}),
        ...(value.includeSubagentSignals === true ? { includeSubagentSignals: true } : {}),
      };
    }
    if (value.op === "subscribe") return { ...target, op: "subscribe" };
    if (value.op === "listCommands") return { ...target, op: "listCommands" };
    if (value.op === "newSession" && Object.keys(value).length === 6) return { ...target, op: "newSession" };
    if (value.op === "savedSessionIdentity" && Object.keys(value).length === 6) return { ...target, op: "savedSessionIdentity" };
    // The bridge resolves the saved key to a host file before sending this internal request.
    if (value.op === "resumeSavedSession" && Object.keys(value).length === 8 &&
      supportsSavedSessionId(value.savedSessionId) && supportsSessionPath(value.sessionFile)) {
      return { ...target, op: "resumeSavedSession", savedSessionId: value.savedSessionId, sessionFile: value.sessionFile };
    }
    if (value.op === "listHistory" && Object.keys(value).length === 6) return { ...target, op: "listHistory" };
    if (value.op === "navigateHistory" && Object.keys(value).length === 10 && matches(value.revision, INSTANCE_ID) &&
      matches(value.nodeId, ENTRY_ID) && typeof value.summarize === "boolean" && matches(value.operationId, INSTANCE_ID)) {
      return { ...target, op: "navigateHistory", revision: value.revision, nodeId: value.nodeId,
        summarize: value.summarize, operationId: value.operationId };
    }
    if (value.op === "readModelSettings" && Object.keys(value).length === 6) return { ...target, op: "readModelSettings" };
    if (value.op === "setModelSettings" && Object.keys(value).length === 8 && matches(value.revision, INSTANCE_ID)) {
      const { change, revision } = value;
      if (!change || typeof change !== "object") return;
      if (change.kind === "model" && Object.keys(change).length === 3 &&
        supportsModelIdentifier(change.provider) && supportsModelIdentifier(change.id)) {
        return { ...target, op: "setModelSettings", revision, change: { kind: "model", provider: change.provider, id: change.id } };
      }
      if (change.kind === "effort" && Object.keys(change).length === 2 && supportsModelIdentifier(change.effort)) {
        return { ...target, op: "setModelSettings", revision, change: { kind: "effort", effort: change.effort } };
      }
    }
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
  history(includeSend: boolean, includeDetails: boolean, includeActivity: boolean): Iterable<Message>; // Newest first.
  subagents(includeActivity: boolean, includeSubagentSignals: boolean): SubagentSnapshot;
  work?(): Omit<Work, "subagents">;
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

  function handle(request: Exclude<Request, ModelSettingsOperation | { op: "subscribe" | "newSession" | "savedSessionIdentity" | "resumeSavedSession" | "listHistory" | "navigateHistory" }>): Reply {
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
    const includeActivity = request.includeActivity === true;
    const { running, progress } = pi.subagents(includeActivity, includeActivity && request.includeSubagentSignals === true);
    const reply: Extract<Reply, { messages: Message[] }> = {
      status: "ok", instanceId, draftRevision, draft, activity,
      ...(includeSend ? { sendEpoch } : {}),
      ...(request.includeStop && activity === "working" && stopRevision && pi.getStopHandler?.() ? { stopRevision } : {}),
      queued: pi.queued(), subagents: running, messages: [],
    };
    // Leave room for the bridge's HTTP-only capability on opted-in reads.
    const httpOverhead = includeSend ? Buffer.byteLength(',"inputEnabled":false') : 0;
    let remaining = RESPONSE_LIMIT - Buffer.byteLength(JSON.stringify(reply)) - httpOverhead - 1;
    function spend(bytes: number): boolean {
      if (bytes > remaining) return false;
      remaining -= bytes;
      return true;
    }
    const toolStates: [Message, NonNullable<Message["toolState"]>][] = [];
    const outcomes: [Message, NonNullable<Message["outcome"]>][] = [];
    const outcomeOnly: { index: number; message: Message }[] = [];
    for (const message of pi.history(includeSend, includeDetails, includeActivity)) {
      const { toolState, outcome, ...plain } = message;
      const assistantOutcome = plain.role === "assistant" ? outcome : undefined;
      if (assistantOutcome && !plain.text) {
        if (includeActivity && outcomeOnly.length < OUTCOME_ONLY_LIMIT) {
          outcomeOnly.push({ index: reply.messages.length, message: { ...plain, outcome: assistantOutcome } });
        }
        continue;
      }
      if (!spend(Buffer.byteLength(JSON.stringify(plain)) + 1)) break;
      reply.messages.push(plain);
      if (includeDetails && toolState) toolStates.push([plain, toolState]);
      if (includeActivity && assistantOutcome) outcomes.push([plain, assistantOutcome]);
      if (reply.messages.length === HISTORY_LIMIT) break;
    }

    const includeSignalSource = request.includeSignalSource === true;
    function addSignalSource() {
      const signalSource = includeSignalSource ? pi.signalSource?.() : undefined;
      if (signalSource && INSTANCE_ID.test(signalSource) &&
        spend(Buffer.byteLength(JSON.stringify({ signalSource })) - 1)) reply.signalSource = signalSource;
    }
    if (includeActivity) {
      addSignalSource();
      // Insert only after reserving the legacy selection, in newest-first order.
      let added = 0;
      for (const { index, message } of outcomeOnly) {
        if (!spend(Buffer.byteLength(JSON.stringify(message)) + 1)) continue;
        reply.messages.splice(index + added++, 0, message);
      }
      for (const [message, outcome] of outcomes) {
        if (spend(Buffer.byteLength(JSON.stringify({ outcome })) - 1)) message.outcome = outcome;
      }
    }
    // Optional chrome must not displace send evidence or negotiated outcomes.
    const details = includeDetails ? pi.details?.() : undefined;
    if (details && spend(Buffer.byteLength(JSON.stringify(details)) - 1)) Object.assign(reply, details);
    for (const [message, toolState] of toolStates) {
      if (!spend(Buffer.byteLength(JSON.stringify({ toolState })) - 1)) break;
      message.toolState = toolState;
    }
    if (includeActivity) {
      const work = { ...pi.work?.(), ...(progress === undefined ? {} : { subagents: progress }) };
      if (Object.keys(work).length && spend(Buffer.byteLength(JSON.stringify({ work })) - 1)) reply.work = work;
    } else {
      addSignalSource();
    }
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
  message: { role: string; content?: unknown; toolName?: string; isError?: boolean; stopReason?: string; errorMessage?: string },
  includeSend = false,
  includeDetails = false,
  includeActivity = false,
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
  const outcome = includeActivity && role === "assistant" ? assistantOutcome(message.stopReason, message.errorMessage) : undefined;
  if (!text && role !== "tool" && !outcome) return;
  if (role === "tool") {
    const toolState = includeDetails && message.role === "toolResult" && typeof message.isError === "boolean"
      ? toolOutcome(message.isError) : undefined;
    return { id, role, text, tool: boundedText(message.toolName ?? "", 128), ...(toolState ? { toolState } : {}) };
  }
  return { id, role, text, ...(incomplete ? { textComplete: false } : {}), ...(outcome ? { outcome } : {}) };
}

function assistantOutcome(stopReason?: string, errorMessage?: string): Message["outcome"] {
  if (stopReason === "aborted") return "aborted";
  if (stopReason === "length") return "truncated";
  if (stopReason === "error") {
    const limit = /quota|usage[_ -]?limit|usage_not_included|rate[_ -]?limit|too many requests|resource[_ -]exhausted|\b429\b/i;
    return errorMessage && limit.test(errorMessage) ? "limit" : "error";
  }
}

export function toolOutcome(isError: boolean): Exclude<ToolState, "running"> {
  return isError ? "failed" : "finished";
}
