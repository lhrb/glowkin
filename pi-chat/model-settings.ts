import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";
import { nonce, supportsModelIdentifier } from "./chat.ts";

type ModelInfo = { provider: string; id: string; name: string };
type Model = NonNullable<ExtensionContext["model"]>;
type Effort = ReturnType<ExtensionAPI["getThinkingLevel"]>;

export type ModelSettingsOperation = { op: "readModelSettings" } | {
  op: "setModelSettings";
  revision: string;
  change: { kind: "model"; provider: string; id: string } | { kind: "effort"; effort: string };
};

export interface ModelSettingsSnapshot {
  status: "ok";
  revision: string;
  models: ModelInfo[];
  model: ModelInfo | null;
  effort: string;
  efforts: string[];
}

type ModelContext = Pick<ExtensionContext, "model" | "scopedModels"> & {
  modelRegistry: Pick<ExtensionContext["modelRegistry"], "getAvailable">;
};

function modelKey({ provider, id }: Pick<ModelInfo, "provider" | "id">): string {
  return JSON.stringify([provider, id]);
}

function modelInfo({ provider, id, name }: Model): ModelInfo | undefined {
  if (!supportsModelIdentifier(provider) || !supportsModelIdentifier(id)) return;
  let label = "";
  let bytes = 0;
  for (const character of name) {
    bytes += Buffer.byteLength(character);
    if (bytes > 512) break;
    label += /\p{Cs}/u.test(character) ? "\ufffd" : character;
  }
  return { provider, id, name: label };
}

export function createModelSettings(
  pi: Pick<ExtensionAPI, "getThinkingLevel" | "setModel" | "setThinkingLevel">,
  ctx: ModelContext,
  supportedEfforts: (model: Model) => Effort[],
  guard: { live(): boolean; blocked(): boolean },
) {
  let pending = false;
  let observed: string | undefined;
  let revision = nonce();

  function read() {
    const available = ctx.modelRegistry.getAvailable();
    const scope = ctx.scopedModels;
    const byId = new Map(available.map((model) => [modelKey(model), model]));
    const options = new Map<string, { model: Model; info: ModelInfo; pin?: Effort }>();
    function add(model: Model, pin?: Effort) {
      const info = modelInfo(model);
      if (!info) return;
      const key = modelKey(info);
      if (!options.has(key)) options.set(key, { model, info, pin });
    }
    if (scope.length) {
      for (const { model, thinkingLevel } of scope) {
        const candidate = byId.get(modelKey(model));
        if (candidate) add(candidate, thinkingLevel);
      }
    } else {
      for (const model of available) add(model);
    }

    const active = ctx.model;
    const model = active ? modelInfo(active) : null;
    if (model === undefined) throw new Error("Current Pi model cannot be represented");
    const effort = pi.getThinkingLevel();
    const efforts = active ? supportedEfforts(active) : [];
    const choices = [...options.values()];
    // Pins affect selection even though the wire catalog does not expose them.
    const state = JSON.stringify([model, effort, efforts, choices.map(({ info, pin }) => [info, pin])]);
    if (state !== observed) {
      observed = state;
      revision = nonce();
    }
    return { options, reply: { status: "ok" as const, revision, models: choices.map(({ info }) => info), model, effort, efforts } };
  }

  async function handle(request: ModelSettingsOperation): Promise<ModelSettingsSnapshot | { status: "blocked" | "conflict" }> {
    if (pending) return { status: "blocked" };
    if (request.op === "readModelSettings") return read().reply;
    if (guard.blocked()) return { status: "blocked" };
    const { options, reply } = read();
    if (request.revision !== reply.revision) return { status: "conflict" };
    const { change } = request;
    const key = change.kind === "model" ? modelKey(change) : undefined;
    const selected = key === undefined ? undefined : options.get(key);
    const effort = change.kind === "effort" ? reply.efforts.find((level) => level === change.effort) : undefined;
    if (!selected && effort === undefined) return { status: "conflict" };

    pending = true;
    observed = undefined; // Consume before calling Pi, including no-ops and uncertain handoffs.
    try {
      if (selected) {
        if (!await pi.setModel(selected.model)) throw new Error("Pi did not accept the model");
        if (selected.pin !== undefined) {
          // setModel awaits auth and model_select handlers. Do not write to a
          // changed model/session or an editor that became blocked meanwhile.
          const selectedKey = modelKey(selected.model);
          if (!guard.live() || guard.blocked() || !ctx.model || modelKey(ctx.model) !== selectedKey ||
            read().options.get(selectedKey)?.pin !== selected.pin) {
            throw new Error("Cannot apply the scoped Pi thinking level");
          }
          pi.setThinkingLevel(selected.pin);
        }
      } else if (effort !== undefined) {
        pi.setThinkingLevel(effort);
      }
      if (!guard.live()) throw new Error("Pi session changed during model settings update");
      const confirmed = read().reply;
      if ((key !== undefined && (!confirmed.model || modelKey(confirmed.model) !== key)) ||
          (effort !== undefined && confirmed.effort !== effort)) throw new Error("Cannot confirm Pi model settings");
      return confirmed;
    } finally {
      pending = false;
    }
  }

  return { handle, isPending: () => pending };
}
