import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";

const isTauriDev = process.env.TAURI_ENV_DEBUG === "true" ||
  process.argv.some(a => a.includes("tauri"));

function yoruprismBridge() {
  const resolveBin = () => {
    const envBin = process.env.YORUPRISM_HOST_BIN;
    if (envBin) return envBin;
    const root = path.resolve(fileURLToPath(new URL(".", import.meta.url)));
    return path.join(root, "..", "host", "target", "debug", "yoruprism-host.exe");
  };

  const area = path.join(fileURLToPath(new URL(".", import.meta.url)), "..", ".yoruprism-data");

  let host = null; // { child, inflight:Map<reqId, {resolve,reject}>, buf }
  let nextReq = 1;

  const startHost = () => {
    const bin = resolveBin();
    const probe = spawnSync(bin, ["--echo"], { input: "quit\n" });
    if (probe.error || probe.status !== 0) {
      return { ok: false, reason: `无法启动 backend：${resolveBin()}`, error: probe.error?.message };
    }
    const child = spawn(bin, [area], { stdio: ["pipe", "pipe", "pipe"] });
    let buf = "";
    const inflight = new Map();
    child.stdout.on("data", (chunk) => {
      buf += chunk.toString();
      let idx;
      while ((idx = buf.indexOf("\n")) >= 0) {
        const line = buf.slice(0, idx).trim();
        buf = buf.slice(idx + 1);
        if (!line) continue;
        let msg;
        try {
          msg = JSON.parse(line);
        } catch {
          continue;
        }
        const rid = msg?.request_id;
        if (rid != null && inflight.has(rid)) {
          const { resolve } = inflight.get(rid);
          inflight.delete(rid);
          resolve(msg);
        }
        if (msg?.shutdown === true) child.stdin.end();
      }
    });
    child.stderr.on("data", () => {});
    child.on("exit", () => {
      for (const [, p] of inflight) p.reject(new Error("backend 退出"));
      inflight.clear();
    });
    host = { child, inflight, bin };
    return { ok: true };
  };

  const rpc = (method, params = {}) =>
    new Promise((resolve, reject) => {
      if (!host?.child || host.child.exitCode !== null) {
        const r = startHost();
        if (!r.ok) return reject(new Error(r.reason));
      }
      const id = nextReq++;
      host.inflight.set(id, { resolve, reject });
      const line = JSON.stringify({ request_id: id, method, params }) + "\n";
      host.child.stdin.write(line);
    });

  const killHost = () => {
    if (!host?.child) return;
    try {
      if (host.child.exitCode === null) host.child.stdin.end();
      host.child.kill();
    } catch {
    }
    host = null;
  };

  return {
    name: "yoruprism-bridge",
    configureServer(server) {
      if (!isTauriDev) {
        const r0 = startHost();
        if (!r0.ok) {
          server.config.logger.error(`[yoruprism-bridge] ${r0.reason}`);
        } else {
          server.config.logger.info(`[yoruprism-bridge] backend 就绪：${host.bin}`);
        }
      } else {
        server.config.logger.info(`[yoruprism-bridge] Tauri dev 模式，backend 由 shell 管理`);
      }
      server.middlewares.use("/rpc", (req, res) => {
        if (req.method !== "POST") {
          res.statusCode = 405;
          res.end(JSON.stringify({ error: "method not allowed" }));
          return;
        }
        let body = "";
        req.on("data", (c) => (body += c));
        req.on("end", async () => {
          try {
            const { method, params } = JSON.parse(body || "{}");
            const out = await rpc(method, params || {});
            res.setHeader("Content-Type", "application/json");
            res.end(JSON.stringify(out));
          } catch (e) {
            res.statusCode = 500;
            res.end(JSON.stringify({ error: String(e?.message || e) }));
          }
        });
      });
      server.middlewares.use("/bridge/status", (req, res) => {
        const ready = !!(host?.child && host.child.exitCode === null);
        res.setHeader("Content-Type", "application/json");
        res.end(JSON.stringify({ ready, bin: host?.bin || null }));
      });
      server.httpServer?.on("close", killHost);
    },
    buildEnd() {
      killHost();
    },
  };
}

export default defineConfig({
  plugins: [react(), yoruprismBridge()],
  base: "./",
  server: { port: 5173, strictPort: true },
  define: {
    __BUILD_TIMESTAMP__: JSON.stringify(new Date().toISOString().replace("T", " ").slice(0, 19)),
  },
  optimizeDeps: {
    exclude: ["@babel/standalone"],
    entries: ["index.html"],
  },
});
