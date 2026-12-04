import type { ExtensionAPI, ExtensionCommandContext, ExtensionContext } from "@earendil-works/pi-coding-agent";
import { nonce, sameTarget, type Reply, type Request, type Target } from "./chat.ts";

interface SessionGuard {
  target: Target;
  instanceId: string;
  context: ExtensionContext;
  validate(): Promise<boolean | undefined>;
  live(ctx: ExtensionContext): boolean;
  uiBlocked(): boolean;
  mutationBlocked?(): boolean;
}

export function registerNewSession(pi: Pick<ExtensionAPI, "registerCommand" | "getCommands" | "sendUserMessage">) {
  const name = `glowkin-new-session-${nonce()}`;
  let pending: "checking" | "admitted" | undefined;
  let armed: ((ctx: ExtensionCommandContext) => Promise<void>) | undefined;
  pi.registerCommand(name, {
    handler: async (args, ctx) => {
      if (args !== "" || !armed) return;
      const run = armed;
      armed = undefined;
      await run(ctx);
    },
  });

  function ready(session: SessionGuard, ctx: ExtensionContext): boolean {
    return ctx.isIdle() && !ctx.hasPendingMessages() && !session.uiBlocked() &&
      !ctx.ui.getEditorComponent() && ctx.ui.getEditorText() === "";
  }

  async function request(
    request: Extract<Request, { op: "newSession" }>, session: SessionGuard, flushAcceptance: () => Promise<boolean>,
  ): Promise<Reply | undefined> {
    if (request.instanceId !== session.instanceId || !sameTarget(request, session.target) || !session.live(session.context)) {
      return { status: "conflict" };
    }
    if (pending || session.mutationBlocked?.()) return { status: "blocked" };
    pending = "checking";
    try {
      const valid = await session.validate();
      if (valid === undefined) throw new Error("Cannot verify Pi pane");
      if (!valid || !session.live(session.context)) return { status: "conflict" };
      if (!ready(session, session.context)) return { status: "blocked" };
      // A collision can rename the registered command. Never send text that
      // Pi could resolve as a prompt, skill, or a different command.
      if (pi.getCommands().filter((command) => command.name === name && command.source === "extension").length !== 1) {
        return { status: "unavailable" };
      }
      pending = "admitted";
      const switchAfterReply = async (ctx: ExtensionCommandContext) => {
        if (!await flushAcceptance()) return;
        if (await session.validate() === true && session.live(ctx) && ready(session, ctx)) {
          await ctx.newSession();
        }
        // Pi may have replaced the runtime. Only touch local state now.
      };
      let operation: Promise<void> | undefined;
      armed = (ctx) => (operation = switchAfterReply(ctx));
      try {
        // Pi 1.7 normally enters this handler synchronously. If Pi defers it
        // (e.g. during agent_settled), the later invocation is an unarmed no-op.
        pi.sendUserMessage(`/${name}`, { expandPromptTemplates: true });
      } finally {
        armed = undefined;
      }
      if (!operation) return { status: "blocked" };
      await operation;
    } finally {
      pending = undefined;
    }
  }

  return {
    request,
    isPending: () => pending !== undefined,
    blocksMutation: ({ op }: Request) => pending === "admitted" && (op === "edit" || op === "send" || op === "runCommand"),
  };
}
