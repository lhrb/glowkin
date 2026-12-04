import type { ExtensionAPI, ExtensionCommandContext, ExtensionContext } from "@earendil-works/pi-coding-agent";
import { ENTRY_ID, nonce, toMessage, type HistorySnapshot, type Reply, type Request } from "./chat.ts";

const NODE_LIMIT = 512;
const LABEL_LIMIT = 256;
type Session = ExtensionContext["sessionManager"];
type Entry = ReturnType<Session["getEntries"]>[number];
type NavigationRequest = Extract<Request, { op: "navigateHistory" }>;
type NavigationState = NonNullable<HistorySnapshot["navigation"]>["state"];

function preview(prefix: string, text = ""): string {
  const clean = text.slice(0, 4096).replace(/[\s\p{Cc}\p{Cf}\p{Cs}]+/gu, " ").trim();
  let label = "";
  // Count escaped quotes and backslashes as well as the JSON string delimiters.
  // Even with two maximum-length IDs per node, 512 nodes then fit on the wire.
  let bytes = 2;
  for (const character of clean ? `${prefix}: ${clean}` : prefix) {
    bytes += character === '"' || character === "\\" ? 2 : Buffer.byteLength(character);
    if (bytes > LABEL_LIMIT) break;
    label += character;
  }
  return label.trimEnd();
}

function entryLabel(entry: Entry): string | undefined {
  if (!ENTRY_ID.test(entry.id)) return;
  switch (entry.type) {
    case "message": {
      const message = entry.message;
      if (message.role === "user") return preview("User", toMessage(entry.id, message)?.text);
      if (message.role !== "assistant") return;
      const text = toMessage(entry.id, message)?.text;
      if (text) return preview("Assistant", text);
      if (message.stopReason === "aborted") return "Assistant (aborted)";
      if (message.stopReason === "error") return "Assistant (error)";
      if (message.stopReason === "length") return "Assistant (truncated)";
      return;
    }
    case "custom_message":
      if (entry.display) return preview("Message", toMessage(entry.id, { role: "user", content: entry.content })?.text);
      return;
    case "compaction": return preview("Compaction", entry.summary);
    case "branch_summary": return preview("Branch summary", entry.summary);
  }
}

function project(session: Session, leaf: string | null) {
  const entries = session.getEntries();
  const labels = new Map<string, string>();
  let currentId: string | null = null;
  let current = leaf === null ? undefined : session.getEntry(leaf);
  for (let scanned = 0; current && scanned < entries.length; scanned++) {
    const label = entryLabel(current);
    if (label !== undefined) {
      currentId = current.id;
      labels.set(currentId, label);
      break;
    }
    current = current.parentId === null ? undefined : session.getEntry(current.parentId);
  }
  // Keep the active point, then fill the remaining slots with the latest visible entries.
  for (let i = entries.length - 1; i >= 0 && labels.size < NODE_LIMIT; i--) {
    const entry = entries[i]!;
    if (labels.has(entry.id)) continue;
    const label = entryLabel(entry);
    if (label !== undefined) labels.set(entry.id, label);
  }
  const nodes: HistorySnapshot["nodes"] = [];
  const nearest = new Map<string, string | null>();
  for (const { id, parentId } of entries) {
    if (nearest.has(id)) continue;
    const parent = parentId === null ? null : nearest.get(parentId) ?? null;
    const label = labels.get(id);
    if (label !== undefined) nodes.push({ id, parentId: parent, label });
    nearest.set(id, label === undefined ? parent : id);
    if (nodes.length === labels.size) break;
  }
  return { currentId, nodes };
}

interface NavigationGuard {
  context: ExtensionContext;
  validate(): Promise<boolean | undefined>;
  live(ctx: ExtensionContext): boolean;
  uiBlocked(): boolean;
  newSessionPending(): boolean;
}

export function registerHistory(pi: Pick<ExtensionAPI, "registerCommand" | "getCommands" | "sendUserMessage">) {
  const name = `glowkin-navigate-history-${nonce()}`;
  let displayed: string | undefined;
  let revision = nonce();
  let navigation: HistorySnapshot["navigation"];
  let pending = false;
  let armed: ((ctx: ExtensionCommandContext) => Promise<void>) | undefined;
  pi.registerCommand(name, {
    handler: async (args, ctx) => {
      if (args !== "" || !armed) return;
      const run = armed;
      armed = undefined;
      await run(ctx);
    },
  });

  function list(session: Session): HistorySnapshot {
    const leaf = session.getLeafId();
    const { currentId, nodes } = project(session, leaf);
    const state = JSON.stringify([leaf, currentId, nodes]);
    if (state !== displayed) {
      displayed = state;
      revision = nonce();
    }
    return { status: "ok", revision, currentId, nodes, ...(navigation ? { navigation } : {}) };
  }

  function stillListed(request: NavigationRequest, ctx: ExtensionContext): boolean {
    const latest = list(ctx.sessionManager);
    return latest.revision === request.revision && latest.nodes.some(({ id }) => id === request.nodeId);
  }

  function ready(ctx: ExtensionContext, guard: NavigationGuard, summarize: boolean): boolean {
    return ctx.isIdle() && !ctx.hasPendingMessages() && !guard.uiBlocked() &&
      !ctx.ui.getEditorComponent() && ctx.ui.getEditorText() === "" && (!summarize || !!ctx.model);
  }

  function commandAvailable(): boolean {
    return pi.getCommands().filter((command) => command.name === name && command.source === "extension").length === 1;
  }

  // The endpoint has already validated the live target and connection.
  async function navigate(request: NavigationRequest, guard: NavigationGuard, flushAcceptance: () => Promise<boolean>): Promise<Reply | undefined> {
    const { context: ctx } = guard;
    if (pending || guard.newSessionPending()) return { status: "blocked" };
    if (request.operationId === navigation?.id || !stillListed(request, ctx)) return { status: "conflict" };
    if (!ready(ctx, guard, request.summarize)) return { status: "blocked" };
    if (!commandAvailable()) return { status: "unavailable" };

    const id = request.operationId;
    const finish = (state: NavigationState): undefined => { navigation = { id, state }; };
    pending = true;
    try {
      if (!await flushAcceptance()) return;
      finish("pending");
      try {
        const valid = await guard.validate();
        if (valid === undefined) return finish("uncertain");
        function canNavigate(context: ExtensionContext): boolean {
          return guard.live(context) && ready(context, guard, request.summarize) && stillListed(request, context);
        }
        if (!valid || !canNavigate(ctx)) return finish("cancelled");
        if (!commandAvailable()) return finish("uncertain");

        async function run(commandCtx: ExtensionCommandContext): Promise<NavigationState> {
          if (!canNavigate(commandCtx)) return "cancelled";
          const result = await commandCtx.navigateTree(request.nodeId, { summarize: request.summarize });
          return result.cancelled ? "cancelled" : "succeeded";
        }
        let operation: Promise<NavigationState> | undefined;
        armed = async (commandCtx) => {
          operation = run(commandCtx).catch(() => "uncertain");
          await operation;
        };
        let dispatchFailed = false;
        try {
          // Pi normally enters synchronously. A deferred command is an unarmed no-op.
          pi.sendUserMessage(`/${name}`, { expandPromptTemplates: true });
        } catch {
          dispatchFailed = true;
        } finally {
          armed = undefined;
        }
        const result = await operation;
        finish(dispatchFailed ? "uncertain" : result ?? "uncertain");
      } catch {
        finish("uncertain");
      }
    } finally {
      pending = false;
    }
  }

  return {
    list, navigate, invalidate: () => { displayed = undefined; }, isPending: () => pending,
    blocksMutation: ({ op }: Request) => pending && (op === "edit" || op === "send" || op === "runCommand" || op === "stopRun"),
  };
}
