import { boundedText } from "./chat.ts";

const INVALID_LINE = /[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u;

export type WorkTool = { name: string; target?: string };
type SubagentProgress = {
  id: string;
  type: string;
  task?: string;
  state: "queued" | "running" | "completed" | "stopped" | "failed";
  toolUses?: number;
};
export type Work = { tool?: WorkTool; promptTitle?: string; subagents?: SubagentProgress[] };

export function activityLabel(value: unknown, limit = 128): string | undefined {
  if (typeof value !== "string") return;
  return value.replace(/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]+/gu, " ").trim().slice(0, limit)
    .replace(/\p{Cs}$/u, "").trimEnd() || undefined;
}

export function fileToolTarget(name: string, args: { path?: unknown } | undefined): string | undefined {
  if (name !== "read" && name !== "edit" && name !== "write") return;
  const path = args?.path;
  if (typeof path !== "string" || INVALID_LINE.test(path) || path.includes(":") || path.includes("\\")) return;
  const basename = path.replace(/^@/, "").split("/").at(-1);
  if (basename && basename !== "." && basename !== ".." && /^[a-zA-Z0-9._ -]{1,128}$/.test(basename)) {
    return basename.trim() === basename ? basename : undefined;
  }
}

// Only the fields consumed from the optional provider's public record are needed here.
interface ProviderRecord {
  id?: string;
  type: string;
  description?: string;
  status: string;
  toolUses?: number;
  startedAt?: number;
  completedAt?: number;
}

export interface SubagentsService {
  listAgents(): ProviderRecord[];
}

function subagentState(status: string): SubagentProgress["state"] | undefined {
  switch (status) {
    case "queued": case "running": case "completed": case "stopped": return status;
    case "aborted": return "stopped";
    case "error": return "failed";
  }
}

export type SubagentSnapshot = { running: string[] | null; progress?: SubagentProgress[] };

export function readSubagents(service: SubagentsService | undefined, includeActivity: boolean): SubagentSnapshot {
  try {
    const records = service?.listAgents();
    if (!records) return { running: null };
    // Preserve the legacy summary independently of the richer opt-in view.
    const running = records.filter(({ status }) => status === "running").slice(0, 20)
      .map(({ type }) => boundedText(type, 128));
    if (!includeActivity) return { running };

    const active: SubagentProgress[] = [];
    const terminal: { row: SubagentProgress; time: number }[] = [];
    for (const { id, type, description, status, toolUses, startedAt, completedAt } of records) {
      const state = subagentState(status);
      const label = activityLabel(type);
      // Do not truncate or rewrite IDs: they identify the same row across polls.
      if (typeof id !== "string" || id.length > 128 || INVALID_LINE.test(id) || !id.trim() || !state || !label) continue;
      const task = activityLabel(description, 160);
      const row: SubagentProgress = { id, type: label, state, ...(task ? { task } : {}) };
      if (typeof toolUses === "number" && Number.isInteger(toolUses) && toolUses >= 0 && toolUses <= 1_000_000) {
        row.toolUses = toolUses;
      }
      if (state === "queued" || state === "running") active.push(row);
      else terminal.push({ row, time: completedAt ?? startedAt ?? 0 });
    }
    terminal.sort((a, b) => b.time - a.time);
    const seen = new Set<string>();
    const progress: SubagentProgress[] = [];
    for (const row of active.concat(terminal.map(({ row }) => row))) {
      if (seen.has(row.id)) continue;
      seen.add(row.id);
      progress.push(row);
      if (progress.length === 12) break;
    }
    return { running, progress };
  } catch {
    return { running: null };
  }
}
