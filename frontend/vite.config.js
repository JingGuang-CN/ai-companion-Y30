import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { spawn, spawnSync } from "node:child_process";

// 是否在 Tauri 开发模式下运行（tauri dev 启动时会自动设置此变量）。
// Tauri shell 自己管理 y30-host 子进程，Vite 插件无需重复启动。
const isTauriDev = process.env.TAURI_ENV_DEBUG === "true" ||
  process.argv.some(a => a.includes("tauri"));

/**
 * y30 Node 桥 —— 一个 Vite 插件的 `configureServer` 钩子：
 * - 常驻一个 `y30-host`（backend）子进程（NDJSON-RPC over stdio）。
 * - 提供 `POST /rpc`：{method, params} → 写一行请求、等对应 request_id 的响应返回 JSON。
 * - 提供 `GET /bridge/status`：返回 backend 是否就绪、路径、sidecar/快照计数。
 * - 进程退出时（vite 关闭）主动向 backend 发 shutdown，确保无残留子进程。
 *
 * 在 Tauri dev 模式下此插件不启动 y30-host（由 shell 负责），但仍保留 /rpc 路由
 * 供浏览器直接调试使用（fallback 路径）。
 */
function y30Bridge() {
  /// 解析 backend 可执行路径：优先环境变量，缺省用构建产物。
  const resolveBin = () => {
    const envBin = process.env.Y30_HOST_BIN;
    if (envBin) return envBin;
    const root = path.resolve(fileURLToPath(new URL(".", import.meta.url)));
    return path.join(root, "..", "host", "target", "debug", "y30-host.exe");
  };

  const area = path.join(fileURLToPath(new URL(".", import.meta.url)), "..", ".y30-data");

  let host = null; // { child, inflight:Map<reqId, {resolve,reject}>, buf }
  let nextReq = 1;

  const startHost = () => {
    const bin = resolveBin();
    const probe = spawnSync(bin, ["--echo"], { input: "quit\n" }); // 轻量自检可执行可用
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
      /* 静默 */
    }
    host = null;
  };

  return {
    name: "y30-bridge",
    configureServer(server) {
      if (!isTauriDev) {
        const r0 = startHost();
        if (!r0.ok) {
          server.config.logger.error(`[y30-bridge] ${r0.reason}`);
        } else {
          server.config.logger.info(`[y30-bridge] backend 就绪：${host.bin}`);
        }
      } else {
        server.config.logger.info(`[y30-bridge] Tauri dev 模式，backend 由 shell 管理`);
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
  plugins: [react(), y30Bridge()],
  base: "./",
  server: { port: 5173, strictPort: true },
  // 每个构建注入唯一时间戳，供前端探针 kernel.bundle-version 判定窗口加载的是
  // 否为最新 dist（防止"改了前端却不生效"的陈旧 bundle）。
  define: {
    __BUILD_TIMESTAMP__: JSON.stringify(new Date().toISOString().replace("T", " ").slice(0, 19)),
  },
  // @babel/standalone 是 UMD/全局脚本，esbuild 预构建会把它的 default 导出转成
  // undefined，导致 dev 模式拿不到 .transform。排除预构建，让它按原始脚本加载，
  // 由运行时的 window.Babel / 模块互操作 fallback 兜底。
  optimizeDeps: {
    exclude: ["@babel/standalone"],
    // 依赖预构建（尤其 --force / 每次全新启动时必然触发）只应扫描主入口
    // index.html。若不限制，esbuild 会把 frontend 下的测试页
    // （test_babel.html / test_renderer.html，含顶层 return / await）也当
    // 候选入口扫描，报 "Top-level return cannot be used inside an
    // ECMAScript module" 刷屏（不影响 5173 serve，但难看且易误判为故障）。
    entries: ["index.html"],
  },
});
