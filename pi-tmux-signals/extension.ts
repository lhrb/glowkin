import { execFile } from "node:child_process";
import { randomBytes } from "node:crypto";
import { lstat } from "node:fs/promises";
import { createConnection, type Socket } from "node:net";
import { dirname, isAbsolute } from "node:path";
import { promisify } from "node:util";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

type RunState = "idle" | "busy" | "done";
type Attention = "needs_input" | "needs_permission";
type Signal = RunState | Attention;
type Endpoint = { path: string; identity: string; topics: boolean };
type SocketSource = string | (() => Promise<Endpoint | undefined>);

const runFile = promisify(execFile);

const topicLeadIn = /^(?:(?:hi|hello|hey(?: there)?|please|kindly|okay|ok|thanks|thank you|would you mind|(?:can|could|would|will) you|i (?:need|want|would like) you to|i d like you to|let s)(?: |$))+/i;
const vagueReply = /^(?:yes|no|sure|sounds good|go ahead|proceed|continue|help(?: me)?|look)$/i;
const genericTask = /^(?:(?:look at|take a look(?: at)?|check|review|fix|do|handle|help (?:me )?with|continue with)(?: |$))?(?:this|that|it|these|those|something|anything)?$/i;

function taskTopic(input: string): string | undefined {
  // Clip before regex work and discard any word the scan limit may have split.
  const prefix = input.slice(0, 1024);
  const sample = prefix.length === input.length ? prefix : prefix.replace(/\S+$/u, "");
  if (/^\s*\/\S/u.test(sample)) return; // Don't title from skill/template commands.
  for (const part of sample.split(/[\r\n\u2028\u2029!?;]+|\.(?=\s|$)/u)) {
    const words = part.normalize("NFC")
      .replace(/\b(can)['’]t\b/gi, "$1 not")
      .replace(/\bwon['’]t\b/gi, "will not")
      .replace(/\b(do|does|did|is|are|was|were|could|would|should|must|has|have|had)n['’]t\b/gi, "$1 not")
      .replace(/\p{M}/gu, "")
      .replace(/[^\p{L}\p{N}._/-]+/gu, " ")
      .trim()
      .replace(topicLeadIn, "");
    let topic = "";
    for (const word of words.split(" ")) {
      const next = topic ? `${topic} ${word}` : word;
      if (Buffer.byteLength(next) > 64) break;
      topic = next;
    }
    const task = topic.replace(/ (?:please|for me)$/i, "");
    if (/\p{L}/u.test(task) && !vagueReply.test(task) && !genericTask.test(task)) {
      // Capitalize the initial ASCII word without altering paths or the byte count.
      return topic.replace(/^[a-z](?=[a-zA-Z]*(?: |$))/, (letter) => letter.toUpperCase());
    }
  }
}

function isSocketPath(path: string): boolean {
  return isAbsolute(path) && !path.includes("\0") && Buffer.byteLength(path) <= 107;
}

async function tmuxDiscovery(tmux: string) {
  // The path itself may contain commas. Resolve only this pane's tmux server.
  const match = /^(\/.+),([1-9][0-9]*),[0-9]+$/s.exec(tmux);
  if (!match) return;
  const [, socket, pid] = match;
  async function lookup() {
    try {
      const { stdout } = await runFile("tmux", ["-N", "-S", socket, "display-message", "-p",
        "#{pid}:#{start_time}\t#{@glowkin-pi-socket}\t#{@glowkin-pi-topic-endpoint}"], { timeout: 1000, maxBuffer: 4096 });
      const [generation, endpoint, topicEndpoint, extra] = stdout.replace(/\n$/, "").split("\t");
      if (!generation.startsWith(`${pid}:`) || !endpoint || extra !== undefined) return;
      return { generation, endpoint, topics: topicEndpoint === endpoint };
    } catch {
      return;
    }
  }
  const initial = await lookup();
  if (!initial) return; // No opt-in: no publisher or retry timer.
  return async (): Promise<Endpoint | undefined> => {
    const current = await lookup();
    if (!current || current.generation !== initial.generation) return;
    const [encoded, ...identity] = current.endpoint.split(":");
    if (!/^(?:[0-9a-f]{2})+$/.test(encoded)) return;
    const path = Buffer.from(encoded, "hex").toString("utf8");
    if (!isSocketPath(path)) return;
    const endpoint = await lstat(path, { bigint: true }).catch(() => undefined);
    if (endpoint?.isSocket() && identity.join(":") === `${endpoint.dev}:${endpoint.ino}:${endpoint.ctimeNs}`) {
      return { path, identity: current.endpoint, topics: current.topics };
    }
  };
}

function openPublisher(pane: string, path: SocketSource) {
  const instance = randomBytes(16).toString("hex");
  const uid = process.geteuid?.();
  let socket: Socket | undefined;
  let retry: NodeJS.Timeout | undefined;
  let stopped = false;
  let state: Signal = "idle";
  let topic: string | undefined;
  let topics = false;
  let sent: string | undefined;
  let writable = false;

  function flush() {
    if (!socket || !writable) return;
    const frame = `${pane}\t${instance}\t${state}${topics && topic ? `\t${topic}` : ""}\n`;
    if (sent === frame) return;
    sent = frame;
    writable = socket.write(frame);
  }

  function scheduleRetry() {
    if (stopped) return;
    retry = setTimeout(() => void connect(), 1000);
    retry.unref();
  }

  async function connect() {
    try {
      const discovered = typeof path === "function" ? await path() : undefined;
      const endpointPath = typeof path === "string" ? path : discovered?.path;
      if (!endpointPath) {
        scheduleRetry();
        return;
      }
      const parent = await lstat(dirname(endpointPath));
      if (!parent.isDirectory() || parent.uid !== uid || (parent.mode & 0o777) !== 0o700) {
        scheduleRetry();
        return;
      }
      const endpoint = await lstat(endpointPath);
      if (stopped) return;
      if (!endpoint.isSocket() || endpoint.uid !== uid) {
        scheduleRetry();
        return;
      }
      const connection = createConnection({ path: endpointPath });
      socket = connection;
      connection.unref();
      connection.on("error", () => connection.destroy());
      connection.on("close", () => {
        socket = undefined;
        writable = false;
        sent = undefined;
        scheduleRetry();
      });
      connection.on("connect", async () => {
        // The stable path may have been rebound while connect was in flight.
        if (discovered && typeof path === "function") {
          const current = await path();
          if (current?.identity !== discovered.identity || current.topics !== discovered.topics) {
            connection.destroy();
            return;
          }
        }
        if (stopped || socket !== connection) return;
        topics = discovered?.topics ?? false;
        writable = true;
        flush();
      });
      connection.on("drain", () => {
        writable = true;
        flush();
      });
      // The receiver sends nothing. Read EOF so a stopped receiver can reconnect.
      connection.resume();
    } catch {
      scheduleRetry();
    }
  }

  void connect();
  return {
    instance,
    publish(next: Signal, nextTopic: string | undefined) {
      state = next;
      topic = nextTopic;
      flush();
    },
    close() {
      stopped = true;
      clearTimeout(retry);
      socket?.destroy();
    },
  };
}

export default function (pi: ExtensionAPI) {
  const { TMUX: tmux, TMUX_PANE: pane, GLOWKIN_PI_SIGNALS_SOCKET: manualPath } = process.env;
  if (!tmux || !pane || !/^%[0-9]{1,10}$/.test(pane)) return;
  if (manualPath !== undefined && !isSocketPath(manualPath)) return;

  let publisher: ReturnType<typeof openPublisher> | undefined;
  let captureTopic = manualPath === undefined && process.env.GLOWKIN_PI_TOPICS !== "0";
  let topic: string | undefined;
  let shutDown = false;
  let run: RunState = "idle";
  let stoppedNormally = false;
  let completed = false;
  const attention = new Map<string, Attention>();

  function visibleState(): Signal {
    for (const state of attention.values()) {
      if (state === "needs_permission") return state;
    }
    return attention.size ? "needs_input" : run;
  }

  const publish = () => publisher?.publish(visibleState(), topic);
  pi.on("input", (event, ctx) => {
    if (!captureTopic || shutDown || topic || ctx.mode !== "tui" || event.source !== "interactive") return;
    topic = taskTopic(event.text);
    if (topic) publish();
  });
  const unsubscribe = pi.events.on("glowkin:attention", (event) => {
    if (!event || typeof event !== "object" || Array.isArray(event)) return;
    const provider: unknown = Object.getOwnPropertyDescriptor(event, "provider")?.value;
    const state: unknown = Object.getOwnPropertyDescriptor(event, "state")?.value;
    if (typeof provider !== "string" || !/^[a-z0-9][a-z0-9._-]{0,63}$/.test(provider)) return;
    if (state === "clear") {
      if (!attention.delete(provider)) return;
    } else if (state === "needs_input" || state === "needs_permission") {
      // Same-category re-reports can announce a new prompt. Supersede any
      // completion already recorded, but keep tracking future runs underneath.
      if (run === "done") run = "idle";
      attention.set(provider, state);
    } else {
      return;
    }
    publish();
  });

  // Share the live publisher identity with structured chat in this Pi process.
  const sourceKey = Symbol.for("glowkin:pi-signal-source");
  const sources = globalThis as Record<symbol, string | undefined>;
  const attach = (path: SocketSource) => {
    publisher = openPublisher(pane, path);
    sources[sourceKey] = publisher.instance;
    publish(); // Also picks up attention reported by an earlier session_start handler.
  };
  pi.on("session_start", (_event, ctx) => {
    if (ctx.mode !== "tui") return;
    if (manualPath !== undefined) {
      attach(manualPath);
      return;
    }
    void tmuxDiscovery(tmux).then((discover) => {
      if (discover && !shutDown) attach(discover);
      if (!discover) {
        captureTopic = false;
        topic = undefined;
      }
    });
  });
  pi.on("session_shutdown", () => {
    shutDown = true;
    unsubscribe();
    attention.clear();
    if (publisher && sources[sourceKey] === publisher.instance) delete sources[sourceKey];
    publisher?.close();
    publisher = undefined;
  });

  function start() {
    stoppedNormally = false;
    completed = false;
    run = "busy";
    publish();
  }
  pi.on("before_agent_start", start);
  pi.on("agent_start", start);
  pi.on("agent_end", (event) => {
    stoppedNormally = event.messages.findLast((message) => message.role === "assistant")?.stopReason === "stop";
  });
  pi.on("agent_before_settle", (event) => {
    completed = event.outcome === "completed";
  });
  pi.on("agent_settled", (event, ctx) => {
    // An earlier boundary may have continued or been truncated. Only the
    // last low-level run's normal stop at final, non-aborted settlement counts.
    run = !ctx.isIdle() ? "busy" : !event.aborted && completed && stoppedNormally ? "done" : "idle";
    stoppedNormally = false;
    completed = false;
    publish();
  });
}
