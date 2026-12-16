import { lstatSync, mkdirSync, chmodSync } from "node:fs";
import { createConnection, createServer, type Socket } from "node:net";
import { join } from "node:path";
import { parseRequest, REQUEST_LIMIT, RESPONSE_LIMIT, type DraftFrame, type Reply, type Request } from "./chat.ts";

const UNAVAILABLE = '{"status":"unavailable"}\n';
const TIMEOUT = 1750;
const SAMPLE_MS = 20;
const HEARTBEAT_MS = 1000;
const MAX_SUBSCRIPTIONS = 3;

export interface DraftSubscription {
  sample(): Required<DraftFrame> | undefined;
  validate(): Promise<boolean>;
}

export function prepareSocketDirectory(): string | undefined {
  const uid = process.geteuid?.();
  if (uid === undefined) return;
  const directory = `/tmp/glowkin-chat-${uid}`;
  try {
    try {
      mkdirSync(directory, { mode: 0o700 });
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "EEXIST") return;
    }
    const info = lstatSync(directory);
    if (info.isDirectory() && info.uid === uid && (info.mode & 0o7777) === 0o700) return directory;
  } catch {
    // Untrusted or unavailable local endpoint.
  }
}

export function activeEndpointGone(directory: string, marker: string): Promise<boolean> | boolean {
  const match = /^active:([a-f0-9]{32})$/.exec(marker);
  if (!match) return marker === "" || /^exited:[a-f0-9]{32}$/.test(marker);
  const path = join(directory, `${match[1]}.sock`);
  return new Promise((resolve) => {
    const socket = createConnection(path);
    const timer = setTimeout(() => finish(false), 250);
    function finish(gone: boolean) {
      clearTimeout(timer);
      socket.destroy();
      resolve(gone);
    }
    socket.once("connect", () => finish(false));
    socket.once("error", (error: NodeJS.ErrnoException) => {
      finish(error.code === "ENOENT" || error.code === "ECONNREFUSED");
    });
  });
}

export async function openEndpoint(
  directory: string,
  instanceId: string,
  dispatch: (
    request: Request, connected: () => boolean, flushAcceptance: () => Promise<boolean>,
  ) => Promise<Reply | DraftSubscription | undefined>,
): Promise<(() => void) | undefined> {
  const path = join(directory, `${instanceId}.sock`);
  const clients = new Set<Socket>();
  let subscriptions = 0;
  const server = createServer({ allowHalfOpen: true }, (socket) => {
    clients.add(socket);
    const timer = setTimeout(() => socket.destroy(), TIMEOUT);
    socket.once("close", () => {
      clients.delete(socket);
      clearTimeout(timer);
    });
    socket.on("error", () => socket.destroy());

    let chunks: Buffer[] = [];
    let bytes = 0;
    function receive(chunk: Buffer) {
      bytes += chunk.length;
      const newline = chunk.indexOf(10);
      if (bytes <= REQUEST_LIMIT && newline < 0) {
        chunks.push(chunk);
        return;
      }
      socket.off("data", receive);
      socket.pause();
      let request: Request | undefined;
      if (bytes <= REQUEST_LIMIT && newline === chunk.length - 1) {
        chunks.push(chunk.subarray(0, newline));
        request = parseRequest(Buffer.concat(chunks, bytes - 1));
      }
      chunks = [];
      if (!request) {
        socket.end(UNAVAILABLE);
        return;
      }
      if (request.op === "subscribe") {
        if (subscriptions >= MAX_SUBSCRIPTIONS) {
          socket.end('{"status":"conflict"}\n');
          return;
        }
        subscriptions++;
        socket.once("close", () => { subscriptions--; });
        // Unlike one-shot requests, a subscriber must keep its write side open.
        socket.on("end", () => socket.destroy());
        socket.on("data", () => socket.destroy());
        socket.resume();
      }
      // Don't turn an uncertain outcome into a definite rejection or an unsupported peer.
      const separateAcceptance = request.op === "newSession" || request.op === "resumeSavedSession" ||
        request.op === "navigateHistory";
      const disconnectOnFailure = separateAcceptance || request.op === "send" || request.op === "listCommands" ||
        request.op === "listHistory" || request.op === "runCommand" || request.op === "stopRun" ||
        request.op === "readModelSettings" || request.op === "setModelSettings" || request.op === "savedSessionIdentity";
      const flushAcceptance = () => new Promise<boolean>((resolve) => {
        if (!separateAcceptance || socket.destroyed || socket.writableEnded) return resolve(false);
        function finish(flushed: boolean) {
          socket.off("finish", onFinish);
          socket.off("close", onClose);
          resolve(flushed);
        }
        const onFinish = () => finish(!socket.destroyed);
        const onClose = () => finish(false);
        // 'finish' means the reply reached the OS, not that the peer read it.
        socket.once("finish", onFinish);
        socket.once("close", onClose);
        socket.end('{"status":"ok"}\n');
      });
      void dispatch(request, () => !socket.destroyed, flushAcceptance).then((reply) => {
        if (!reply || socket.destroyed) return;
        if ("sample" in reply) {
          clearTimeout(timer);
          subscribe(socket, reply);
          return;
        }
        const line = `${JSON.stringify(reply)}\n`;
        if (Buffer.byteLength(line) <= RESPONSE_LIMIT) socket.end(line);
        else if (disconnectOnFailure) socket.destroy();
        else socket.end(UNAVAILABLE);
      }).catch(() => {
        if (disconnectOnFailure) socket.destroy();
        else if (!socket.destroyed) socket.end(UNAVAILABLE);
      });
    }
    socket.on("data", receive);
  });
  server.maxConnections = 8;
  const listening = await new Promise<boolean>((resolve) => {
    server.on("error", () => resolve(false));
    server.listen(path, () => resolve(true));
  });
  if (!listening) return;
  const close = () => {
    for (const client of clients) client.destroy();
    server.close();
  };
  try {
    chmodSync(path, 0o600);
    server.unref();
    return close;
  } catch {
    close();
  }
}

function subscribe(socket: Socket, source: DraftSubscription) {
  let previous: Required<DraftFrame> | undefined;
  function write(frame: DraftFrame) {
    const line = `${JSON.stringify(frame)}\n`;
    if (socket.writableLength + Buffer.byteLength(line) > RESPONSE_LIMIT) socket.destroy();
    else socket.write(line);
  }
  function publish() {
    try {
      const current = source.sample();
      if (!current) return socket.destroy();
      const { draft, ...metadata } = current;
      if (!previous || draft !== previous.draft) write(current);
      else if (metadata.draftRevision !== previous.draftRevision ||
          metadata.editable !== previous.editable || metadata.sendable !== previous.sendable) write(metadata);
      previous = current;
    } catch {
      socket.destroy();
    }
  }
  const sampler = setInterval(publish, SAMPLE_MS);
  let heartbeat: NodeJS.Timeout;
  function recheck() {
    heartbeat = setTimeout(() => {
      void source.validate().then((valid) => {
        if (socket.destroyed) return;
        if (!valid) return socket.destroy();
        if (previous) {
          const { draft: _, ...metadata } = previous;
          write(metadata);
        }
        if (!socket.destroyed) recheck();
      }).catch(() => socket.destroy());
    }, HEARTBEAT_MS);
  }
  recheck();
  socket.once("close", () => {
    clearInterval(sampler);
    clearTimeout(heartbeat);
  });
  publish();
}
