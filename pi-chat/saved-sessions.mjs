// Host-only adapter. Run with Node (also valid as an embedded ES module via -e).
import { accessSync, constants, readFileSync, realpathSync, statSync } from "node:fs";
import { delimiter, dirname, isAbsolute, join, relative, sep } from "node:path";
import { pathToFileURL } from "node:url";

function pathPi() {
  // Only inspect absolute PATH entries; never load a package from a project's cwd.
  for (const dir of (process.env.PATH ?? "").split(delimiter)) {
    if (!isAbsolute(dir)) continue;
    try {
      const pi = join(dir, "pi");
      accessSync(pi, constants.X_OK);
      if (statSync(pi).isFile()) return realpathSync(pi);
    } catch { /* try the next PATH entry */ }
  }
  throw new Error("Pi is not on PATH");
}

function piPackage() {
  let executable = pathPi();
  // Pi's managed installer uses a shim with an adjacent release pointer.
  const install = join(dirname(dirname(executable)), "install");
  let version;
  try { version = readFileSync(join(install, "current-version"), "utf8").trim(); } catch { /* npm install */ }
  if (version && /^[A-Za-z0-9._+-]+$/.test(version) && version !== "." && version !== "..") {
    executable = realpathSync(join(install, "releases", version, "node_modules", ".bin", "pi"));
  }
  for (let dir = dirname(executable); dirname(dir) !== dir; dir = dirname(dir)) {
    let pkg;
    try { pkg = JSON.parse(readFileSync(join(dir, "package.json"), "utf8")); } catch { continue; }
    if (pkg.name !== "@earendil-works/pi-coding-agent" || typeof pkg.bin?.pi !== "string") continue;
    if (relative(dir, executable) !== pkg.bin.pi.split("/").join(sep)) continue;
    return pathToFileURL(join(dir, "dist/index.js")).href;
  }
  throw new Error("Pi's SDK was not found next to the executable on PATH");
}

function line(text, limit) {
  const cleaned = (typeof text === "string" ? text : "").replace(/[\s\p{Cc}\p{Cf}\p{Cs}]+/gu, " ").trim();
  let result = "";
  for (const char of cleaned) {
    limit -= Buffer.byteLength(char);
    if (limit < 0) break;
    result += char;
  }
  return result.trimEnd();
}

function usablePath(path) {
  return typeof path === "string" && isAbsolute(path) && !path.includes("\0") && Buffer.byteLength(path) <= 4096;
}

const { SessionManager } = await import(piPackage());
const sessions = await SessionManager.listAll(undefined, AbortSignal.timeout(8_000));
const rows = [];
for (const session of sessions) {
  const { id, path: file, cwd, modified } = session;
  if (typeof id !== "string" || id.length > 128 || !/^[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?$/.test(id) ||
      !usablePath(file) || !usablePath(cwd) || !Number.isFinite(modified.getTime())) continue;
  const prompt = session.firstMessage === "(no messages)" ? "" : line(session.firstMessage, 80);
  rows.push({ id, file, cwd,
    name: line(session.name, 128) || prompt || "Untitled chat",
    preview: line(session.firstMessage, 256),
    lastActivity: modified.toISOString(),
  });
}
process.stdout.write(JSON.stringify(rows));
