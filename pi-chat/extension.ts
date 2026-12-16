import { getSupportedThinkingLevels } from "@earendil-works/pi-ai/compat";
import { CustomEditor, type ExtensionAPI, type ExtensionContext } from "@earendil-works/pi-coding-agent";
import { TuiAltScreen, TuiMainScreen } from "@earendil-works/pi-tui";
import { activityLabel, fileToolTarget, readSubagents, type SubagentsService } from "./activity.ts";
import { createChat, nonce, sameTarget, toMessage, toolOutcome, type Activity, type Message, type ToolRun } from "./chat.ts";
import { registerHistory } from "./history.ts";
import { createModelSettings } from "./model-settings.ts";
import { registerNewSession } from "./new-session.ts";
import { tmuxPane } from "./pane.ts";
import { savedSessionIdentity } from "./saved-session-socket.ts";
import { activeEndpointGone, openEndpoint, prepareSocketDirectory } from "./socket.ts";

function findSubagents(): SubagentsService | undefined {
  // The installed provider's getSubagentsService() reads this symbol. Capture
  // the service at TUI start rather than following other runtimes in-process.
  const key = Symbol.for("@gotgenes/pi-subagents:service");
  const service = (globalThis as Record<symbol, SubagentsService | undefined>)[key];
  return typeof service?.listAgents === "function" ? service : undefined;
}

type Session = ExtensionContext["sessionManager"];
type AgentMessage = Extract<ReturnType<Session["getBranch"]>[number], { type: "message" }>["message"];

export default function (pi: ExtensionAPI) {
  const pane = tmuxPane(process.env);
  if (!pane) return;
  const newSession = registerNewSession(pi);
  const piHistory = registerHistory(pi);

  let shutdown = false;
  let fromSignal = false;
  let stopInput: (() => void) | undefined;
  let stopSocket: (() => void) | undefined;
  let release: ((exited: boolean) => Promise<void>) | undefined;
  let invalidateDraft: (() => void) | undefined;
  let setRunActive: ((active: boolean) => void) | undefined;
  let resetHistory: (() => void) | undefined;
  let compacting = false;
  let prompting = false;
  let promptTitle: string | undefined;
  let live: Message | undefined;
  let liveId: string | undefined;
  const ids = new WeakMap<AgentMessage, string>();
  // Use Pi's call ID only in memory. Transient summaries never become chat/send evidence.
  const toolRuns = new Map<string, { run: ToolRun; target?: string }>();
  const markSignal = () => { fromSignal = true; };

  function* history(session: Session, includeSend: boolean, includeDetails: boolean, includeActivity: boolean): Iterable<Message> {
    if (live) yield live;
    let entry = session.getLeafEntry();
    for (let scanned = 0; entry && scanned < 1024; scanned++) {
      if (entry.type === "message") {
        const message = toMessage(ids.get(entry.message) ?? entry.id, entry.message, includeSend, includeDetails, includeActivity);
        if (message) yield message;
      }
      entry = entry.parentId === null ? undefined : session.getEntry(entry.parentId);
    }
  }

  pi.on("session_start", async (_event, ctx) => {
    if (ctx.mode !== "tui" || !ctx.hasUI || !process.stdin.isTTY || !process.stdout.isTTY) return;
    // Both interactive and signal-triggered Pi shutdown use reason "quit".
    process.prependListener("SIGHUP", markSignal);
    process.prependListener("SIGTERM", markSignal);
    try {
      const target = await pane.inspect();
      if (shutdown || fromSignal || !target || !pane.foreground(target)) return;
      const directory = prepareSocketDirectory();
      if (!directory || !await activeEndpointGone(directory, target.marker) || shutdown || fromSignal) return;

      const instanceId = nonce();
      const marker = `active:${instanceId}`;
      const sessionId = ctx.sessionManager.getSessionId();
      const subagents = findSubagents();
      function activity(): Activity {
        if (compacting) return "compacting";
        if (prompting) return "respond_on_pc";
        return ctx.isIdle() ? "idle" : "working";
      }
      let focusedEditor: () => CustomEditor | undefined = () => undefined;
      const chat = createChat(instanceId, target, {
        getStopHandler: () => {
          if (ctx.ui.getEditorComponent()) return;
          const editor = focusedEditor();
          // Pi routes Escape to autocomplete first when it is open.
          if (editor && !editor.isShowingAutocomplete()) return editor.onEscape;
        },
        getDraft: () => ctx.ui.getEditorComponent() ? null : ctx.ui.getEditorText(),
        setDraft: (text) => {
          ctx.ui.setEditorText(text);
          // Pi's setter does not request a render. Clearing our unused footer
          // key repaints without replacing the editor or introducing UI text.
          ctx.ui.setStatus("glowkin-chat", undefined);
        },
        send: (text) => pi.sendUserMessage(text, { expandPromptTemplates: false }),
        commands: {
          getCommands: () => pi.getCommands(),
          editorBlocked: () => !!ctx.ui.getEditorComponent(),
          sendUserMessage: (text, options) => pi.sendUserMessage(text, options),
        },
        activity,
        queued: () => ctx.hasPendingMessages(),
        history: (includeSend, includeDetails, includeActivity) => history(ctx.sessionManager, includeSend, includeDetails, includeActivity),
        signalSource: () => (globalThis as Record<symbol, string | undefined>)[Symbol.for("glowkin:pi-signal-source")],
        details: () => {
          const name = ctx.model?.name?.trim();
          const model = name && name.length <= 128 && !/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(name) ? name : undefined;
          return { model, toolRuns: toolRuns.size ? [...toolRuns.values()].map(({ run }) => run) : undefined };
        },
        subagents: (includeActivity, includeSubagentSignals) => readSubagents(subagents, includeActivity, includeSubagentSignals),
        work: () => {
          const current = [...toolRuns.values()].findLast(({ run }) => run.state === "running");
          return {
            ...(current ? { tool: { name: current.run.tool, ...(current.target ? { target: current.target } : {}) } } : {}),
            ...(promptTitle ? { promptTitle } : {}),
          };
        },
      });
      let previousLeaf: string | null = null;
      function checkAncestry() {
        const session = ctx.sessionManager;
        const leaf = session.getLeafId();
        if (leaf !== previousLeaf && piHistory.isPending()) {
          // Navigation can also move forward or away from an empty branch.
          toolRuns.clear();
          chat.resetHistory();
        } else if (previousLeaf !== null && leaf !== previousLeaf) {
          let entry = session.getLeafEntry();
          // A preceding session_tree handler can await after Pi changes the
          // branch. Do not expose that branch under an already observed epoch.
          for (let scanned = 0; entry && entry.id !== previousLeaf && scanned < 1024; scanned++) {
            entry = entry.parentId === null ? undefined : session.getEntry(entry.parentId);
          }
          if (entry?.id !== previousLeaf) {
            toolRuns.clear();
            chat.resetHistory();
          }
        }
        previousLeaf = leaf;
      }
      const liveTarget = (context: ExtensionContext) =>
        !shutdown && !fromSignal && context.mode === "tui" && context.hasUI &&
        context.sessionManager.getSessionId() === sessionId && pane.foreground(target);
      const validate = async () => !shutdown && !fromSignal && await pane.validate(target, marker);
      const settings = createModelSettings(pi, ctx, getSupportedThinkingLevels, {
        live: () => liveTarget(ctx),
        blocked: () => {
          const editor = focusedEditor();
          return activity() !== "idle" || ctx.hasPendingMessages() || !!ctx.ui.getEditorComponent() ||
            !editor || editor.isShowingAutocomplete() || newSession.isPending() || piHistory.isPending();
        },
      });
      const close = await openEndpoint(directory, instanceId, async (request, connected, flushAcceptance) => {
        if (request.op === "newSession" || request.op === "resumeSavedSession") {
          return newSession.request(request, {
            target, instanceId, context: ctx, live: liveTarget,
            validate,
            uiBlocked: () => compacting || prompting || !focusedEditor(),
            mutationBlocked: () => piHistory.isPending() || settings.isPending(),
          }, flushAcceptance);
        }
        const modelSettings = request.op === "readModelSettings" || request.op === "setModelSettings";
        const strictTarget = modelSettings || request.op === "savedSessionIdentity" ||
          request.op === "listCommands" || request.op === "runCommand" ||
          request.op === "listHistory" || request.op === "navigateHistory" || request.op === "send" || request.op === "stopRun";
        const rejected = { status: strictTarget || request.op === "subscribe" ? "conflict" : "unavailable" } as const;
        if (request.instanceId !== instanceId || !sameTarget(request, target) || shutdown || fromSignal) return rejected;
        const valid = await pane.validate(target, marker);
        if (strictTarget && valid === undefined) throw new Error("Cannot verify Pi pane");
        if (!valid || !connected() || !liveTarget(ctx)) return rejected;
        if (request.op === "savedSessionIdentity") return savedSessionIdentity(ctx);
        if (request.op === "subscribe") {
          return {
            sample: () => {
              if (!liveTarget(ctx)) return;
              const frame = chat.draftFrame();
              return piHistory.isPending() ? { ...frame, editable: false, sendable: false } : frame;
            },
            validate: async () => await pane.validate(target, marker) === true && liveTarget(ctx),
          };
        }
        if (modelSettings) return settings.handle(request);
        if (request.op === "listHistory") return piHistory.list(ctx.sessionManager);
        if (request.op === "navigateHistory") {
          if (settings.isPending()) return { status: "blocked" };
          return piHistory.navigate(request, {
            context: ctx, validate, live: liveTarget,
            uiBlocked: () => {
              const editor = focusedEditor();
              return compacting || prompting || !editor || editor.isShowingAutocomplete();
            },
            newSessionPending: newSession.isPending,
          }, flushAcceptance);
        }
        if (newSession.blocksMutation(request) || piHistory.blocksMutation(request) ||
          (settings.isPending() && (request.op === "send" || request.op === "runCommand"))) return { status: "blocked" };
        if (request.op === "send" || (request.op === "read" && request.includeSend)) checkAncestry();
        return chat.handle(request);
      });
      if (!close) return;
      stopSocket = close;
      if (shutdown || fromSignal) {
        close();
        stopSocket = undefined;
        return;
      }
      // Set cleanup before awaiting tmux; shutdown may start while the client
      // is waiting for its result. Clearing a marker we never owned is a no-op.
      const claimed = Promise.resolve(pane.claim(target, marker));
      release = async (exited) => {
        await claimed;
        await pane.release(target, marker, exited ? `exited:${instanceId}` : undefined);
      };
      if (!await claimed || shutdown || fromSignal) {
        if (!shutdown) {
          close();
          stopSocket = undefined;
          await release(false);
        }
        return;
      }
      // Pi's built-in selectors take focus without emitting ui_prompt events.
      // A zero-line widget gives us the public TUI focus query without changing the editor.
      ctx.ui.setWidget("glowkin-chat-focus", (tui) => {
        focusedEditor = () => {
          if (!(tui instanceof TuiMainScreen || tui instanceof TuiAltScreen) || tui.hasOverlay()) return;
          const editor = tui.getFocusedComponent();
          if (editor instanceof CustomEditor) return editor;
        };
        return { render: () => [], invalidate() {} };
      }, { placement: "belowEditor" });
      invalidateDraft = chat.invalidate;
      setRunActive = chat.setRunActive;
      resetHistory = () => {
        previousLeaf = ctx.sessionManager.getLeafId();
        chat.resetHistory();
      };
      // Rotate the revision even if a PC edit is undone between two reads.
      stopInput = ctx.ui.onTerminalInput(() => {
        chat.invalidate();
        return undefined;
      });
    } catch {
      stopSocket?.();
      stopSocket = undefined;
      await release?.(false);
      release = undefined;
    }
  });

  pi.on("session_before_compact", () => { compacting = true; invalidateDraft?.(); });
  pi.on("session_compact", () => { compacting = false; invalidateDraft?.(); });
  pi.on("session_compact_failed", () => { compacting = false; invalidateDraft?.(); });
  pi.on("ui_prompt_start", ({ title }) => { prompting = true; promptTitle = activityLabel(title); invalidateDraft?.(); });
  pi.on("ui_prompt_end", () => { prompting = false; promptTitle = undefined; invalidateDraft?.(); });
  pi.on("session_tree", () => {
    piHistory.invalidate();
    live = undefined;
    liveId = undefined;
    toolRuns.clear();
    resetHistory?.();
  });
  pi.on("tool_execution_start", (event) => {
    if (!invalidateDraft || event.parentToolCallId !== undefined || toolRuns.size >= 20) return;
    // Show only names Pi declared to the model. Project a basename separately for file tools.
    if (!/^[a-zA-Z0-9_.-]{1,128}$/.test(event.toolName) || !pi.getActiveTools().includes(event.toolName)) return;
    toolRuns.set(event.toolCallId, {
      run: { id: `tool-${nonce()}`, tool: event.toolName, state: "running" },
      target: fileToolTarget(event.toolName, event.args),
    });
  });
  pi.on("tool_execution_end", (event) => {
    if (event.parentToolCallId !== undefined) return;
    const run = toolRuns.get(event.toolCallId)?.run;
    if (!run) return;
    if (typeof event.isError === "boolean") run.state = toolOutcome(event.isError);
    else toolRuns.delete(event.toolCallId);
  });
  pi.on("turn_start", ({ turnIndex }) => {
    // Pi restores the normal Escape handler on its agent_start, before the first turn.
    if (turnIndex === 0) setRunActive?.(true);
  });
  pi.on("agent_end", () => {
    setRunActive?.(false);
    toolRuns.clear();
  });
  pi.on("message_start", (event) => {
    if (event.message.role !== "assistant" || !invalidateDraft) return;
    live = undefined;
    liveId = `live-${nonce()}`;
  });
  pi.on("message_update", (event) => {
    if (event.message.role === "assistant" && liveId) live = toMessage(liveId, event.message, false, false, true);
  });
  pi.on("message_end", (event) => {
    if (event.message.role === "toolResult") toolRuns.delete(event.message.toolCallId);
    if (event.message.role !== "assistant" || !liveId) return;
    ids.set(event.message, liveId);
    live = undefined;
    liveId = undefined;
  });

  pi.on("session_shutdown", async (event, ctx) => {
    if (ctx.mode !== "tui") return;
    shutdown = true;
    stopSocket?.();
    stopInput?.();
    try {
      await release?.(event.reason === "quit" && !fromSignal);
    } finally {
      process.off("SIGHUP", markSignal);
      process.off("SIGTERM", markSignal);
    }
  });
}
