import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";
import { execFile } from "node:child_process";
import { randomBytes } from "node:crypto";
import { fstatSync, readFileSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { isAbsolute, join } from "node:path";
import { promisify } from "node:util";

const exec = promisify(execFile);
const EXEC_OPTIONS = { timeout: 750, killSignal: "SIGKILL", maxBuffer: 64 * 1024 } as const;

type Stop = () => Promise<void>;

async function run(file: string, args: string[]): Promise<string | undefined> {
  try {
    return (await exec(file, args, EXEC_OPTIONS)).stdout;
  } catch {
    return undefined;
  }
}

function ownsForeground(tty: string): boolean {
  if (!/^\/dev\/pts\/[0-9]+$/.test(tty)) return false;
  try {
    const pane = statSync(tty, { bigint: true });
    const input = fstatSync(0, { bigint: true });
    const output = fstatSync(1, { bigint: true });
    if (!pane.isCharacterDevice() || pane.dev !== input.dev || pane.ino !== input.ino ||
      input.dev !== output.dev || input.ino !== output.ino) return false;

    const stat = readFileSync("/proc/self/stat", "utf8");
    // The parenthesized process name can itself contain spaces or parentheses.
    const end = stat.lastIndexOf(") ");
    if (end < 0) return false;
    const [, , group, , terminal, foreground] = stat.slice(end + 2).split(" ");
    return !!group && /^[1-9][0-9]*$/.test(group) && group === foreground &&
      !!terminal && /^-?[0-9]+$/.test(terminal) && input.rdev !== 0n &&
      BigInt.asUintN(32, BigInt(terminal)) === input.rdev;
  } catch {
    return false;
  }
}

async function start(): Promise<Stop | undefined> {
  if (process.platform !== "linux" || !process.stdin.isTTY || !process.stdout.isTTY) return;
  const pane = process.env.TMUX_PANE;
  const match = /^(\/[^\0\n]+),([1-9][0-9]{0,9}),[0-9]+$/.exec(process.env.TMUX ?? "");
  if (!pane || !/^%[0-9]{1,10}$/.test(pane) || !match) return;
  const [, socket, expectedPid] = match;
  if (!socket) return;

  const home = homedir();
  if (!isAbsolute(home)) return;
  const probe = await run("tmux", ["-N", "-u", "-S", socket, "display-message", "-p", "-t", pane,
    "#{pid}\t#{start_time}\t#{pane_id}\t#{pane_tty}\t#{pane_dead}"]);
  if (probe === undefined) return;
  const [pid, startTime, paneId, tty, dead, extra] = probe.replace(/\n$/, "").split("\t");
  if (!pid || pid !== expectedPid || !startTime || !/^[1-9][0-9]{0,19}$/.test(startTime) ||
    paneId !== pane || dead !== "0" || extra !== undefined || !tty || !ownsForeground(tty)) return;

  const helper = join(home, ".local", "bin", "tmux-herd-names");
  const args = [socket, pane, `${pid}-${startTime}`, randomBytes(16).toString("hex")];
  await run(helper, ["start", ...args]);
  // Even a failed or timed-out start may have applied the label. Stop only our token.
  return async () => { await run(helper, ["stop", ...args]); };
}

export default function (pi: ExtensionAPI) {
  let registration: Promise<Stop | undefined> | undefined;

  pi.on("session_start", async (_event, ctx) => {
    if (ctx.mode !== "tui" || !ctx.hasUI) return;
    registration ??= start().catch(() => undefined);
    await registration;
  });

  pi.on("session_shutdown", async () => {
    const pending = registration;
    registration = undefined;
    const stop = await pending;
    await stop?.();
  });
}
