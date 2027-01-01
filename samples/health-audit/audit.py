#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Y30 健康体检插件（python sidecar）。

职责（真实执行，非套壳）：
1. 通过宿主命令 host_call("core.log.list", ...) 读取宿主全程日志（app.ndjson）；
2. 从日志里识别两种关键证据：
   - 插件文件读取**成功**：出现在 host 扫描日志的「插件清单读取成功: <id> <- <路径>」；
   - 路径/读取**错误**：缺失清单、读取失败、JSON 解析失败、缺 id 等（host 已写 WARN/ERROR）；
3. 归纳成一份体检报告返回调用方：
   { healthy, plugin_read_ok, path_or_read_errors, error_logs, warn_logs, summary }。

用法：前端/宿主经 core.plugin.rpc 调 audit.run。
"""

import json
import sys

PLUGIN_ID = "com.y30.health.audit"
_next_host_id = [1000]


def host_call(method, params):
    """同步调用宿主白名单能力：打印 {host:true} 命令，阻塞读 stdin 直到收到匹配 id 的响应。"""
    _next_host_id[0] += 1
    host_id = _next_host_id[0]
    print(json.dumps({
        "host": True,
        "id": host_id,
        "method": method,
        "params": params
    }, ensure_ascii=False))
    sys.stdout.flush()
    while True:
        line = sys.stdin.readline()
        if not line:
            return {"error": "host closed stdin"}
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except Exception:
            continue
        if obj.get("id") == host_id:
            if "result" in obj:
                return obj["result"]
            return {"error": obj.get("error", "host error")}


def send_response(req_id, result=None, error=None):
    resp = {"jsonrpc": "2.0", "id": req_id}
    if error:
        resp["error"] = {"code": -32000, "message": error}
    else:
        resp["result"] = result
    print(json.dumps(resp, ensure_ascii=False))
    sys.stdout.flush()


def audit_run(req_id, params):
    """读取宿主全程日志并产出体检报告。"""
    raw = host_call("core.log.list", {"limit": 10000})
    entries = raw.get("entries", []) if isinstance(raw, dict) else []
    if isinstance(raw, dict) and raw.get("error"):
        send_response(req_id, error="读取宿主日志失败: %s" % raw["error"])
        return

    read_ok = []
    path_errors = []
    error_logs = []
    warn_logs = []
    for e in entries:
        if not isinstance(e, dict):
            continue
        lvl = e.get("level", "")
        src = e.get("source", "")
        msg = e.get("message", "")
        if not isinstance(msg, str):
            msg = json.dumps(msg, ensure_ascii=False)
        key = "[%s/%s] %s" % (src, lvl, msg)

        # 1) 插件文件读取成功
        if msg.startswith("插件清单读取成功"):
            read_ok.append(msg)
            continue
        # 2) 路径/读取错误：扫描阶段 host 已写入的消息特征
        if ("读取" in msg and ("失败" in msg)) or ("缺少清单" in msg) \
                or ("清单字段无效" in msg) or ("不是 JSON 对象" in msg) \
                or ("清单缺少 id" in msg) or (src == "plugins" and lvl in ("WARN", "ERROR")):
            path_errors.append(key)

        if lvl == "ERROR":
            error_logs.append(key)
        elif lvl == "WARN":
            warn_logs.append(key)

    # 去重（保持顺序）
    def _dedup(seq):
        seen = set()
        out = []
        for x in seq:
            if x not in seen:
                out.append(x)
                seen.add(x)
        return out

    read_ok = _dedup(read_ok)
    path_errors = _dedup(path_errors)
    error_logs = _dedup(error_logs)
    warn_logs = _dedup(warn_logs)

    have_path_error = len(path_errors) > 0
    have_log_error = len(error_logs) > 0
    healthy = not (have_path_error or have_log_error)

    send_response(req_id, {
        "healthy": healthy,
        "plugin_read_ok": read_ok,
        "path_or_read_errors": path_errors,
        "error_logs": error_logs,
        "warn_logs": warn_logs,
        "summary": (
            "共 %d 条日志；插件清单读取成功 %d；路径/读取错误 %d；"
            "ERROR %d，WARN %d；总体%s" % (
                len(entries), len(read_ok), len(path_errors),
                len(error_logs), len(warn_logs),
                "健康" if healthy else "存在问题"
            )
        ),
    })


def on_session_start(req_id, params):
    """宿主广播 core.session.start。仅作存在性确认，不强求参数。"""
    send_response(req_id, {"ok": True, "plugin": PLUGIN_ID})


def handle_request(req):
    method = req.get("method", "")
    params = req.get("params", {}) or {}
    req_id = req.get("id")
    args = params.get("params") if isinstance(params.get("params"), dict) else params
    if method == "audit.run":
        audit_run(req_id, args)
    elif method == "on_session_start":
        on_session_start(req_id, args)
    elif "result" in req:
        pass  # 宿主命令写回（host_call 已消费的兜底）
    else:
        send_response(req_id, error="未知方法: %s" % method)


def main():
    print(json.dumps({
        "jsonrpc": "2.0",
        "method": "plugin.ready",
        "params": {
            "plugin_id": PLUGIN_ID,
            "version": "1.0.0",
            "capabilities": ["audit.run"],
        }
    }))
    sys.stdout.flush()
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            handle_request(json.loads(line))
        except json.JSONDecodeError:
            print(json.dumps({"jsonrpc": "2.0", "error": {"code": -32700, "message": "JSON parse error"}, "id": None}))
            sys.stdout.flush()
        except Exception as e:
            print(json.dumps({"jsonrpc": "2.0", "error": {"code": -32000, "message": str(e)}, "id": None}))
            sys.stdout.flush()


if __name__ == "__main__":
    main()