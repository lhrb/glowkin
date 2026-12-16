import type { ExtensionContext } from "@earendil-works/pi-coding-agent";
import { closeSync, constants, fstatSync, openSync, readSync, realpathSync, statSync } from "node:fs";
import { resolve } from "node:path";
import { supportsSavedSessionId, supportsSessionPath, type Reply, type Request } from "./chat.ts";

type ResumeRequest = Extract<Request, { op: "resumeSavedSession" }>;

// The caller must first verify the live pane and socket instance.
export function savedSessionIdentity(ctx: ExtensionContext): Reply {
  const savedSessionId = ctx.sessionManager.getSessionId();
  const sessionFile = ctx.sessionManager.getSessionFile();
  // The runtime cwd may differ from the stored header (e.g. a Pi cwd override).
  const cwd = ctx.cwd;
  if (!supportsSavedSessionId(savedSessionId) || !supportsSessionPath(cwd) ||
    (sessionFile !== undefined && !supportsSessionPath(sessionFile))) return { status: "unavailable" };
  return { status: "ok", savedSessionId, cwd, ...(sessionFile === undefined ? {} : { sessionFile }) };
}

export function matchesSavedSession(request: ResumeRequest, sourceCwd: string): boolean {
  if (!supportsSessionPath(sourceCwd)) return false;
  try {
    // Pi has no public read-only header lookup by path. SessionManager.open
    // can create, migrate, or repair files, so only read the first JSONL record.
    const fd = openSync(resolve(request.sessionFile), constants.O_RDONLY | constants.O_NONBLOCK);
    try {
      if (!fstatSync(fd).isFile()) return false;
      const buffer = Buffer.alloc(32 * 1024);
      let size = 0;
      while (size < buffer.length) {
        const count = readSync(fd, buffer, size, buffer.length - size, null);
        const newline = buffer.subarray(size, size + count).indexOf(10);
        if (newline >= 0 || count === 0) {
          const bytes = buffer.subarray(0, size + (newline < 0 ? 0 : newline));
          const header = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
          if (header?.type !== "session" || header.id !== request.savedSessionId || !supportsSessionPath(header.cwd)) return false;
          const cwd = realpathSync(sourceCwd);
          return realpathSync(header.cwd) === cwd && statSync(cwd).isDirectory();
        }
        size += count;
      }
      return false;
    } finally {
      closeSync(fd);
    }
  } catch {
    return false;
  }
}
