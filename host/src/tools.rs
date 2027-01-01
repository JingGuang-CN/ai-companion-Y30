//! 工具调用服务（Function Calling）：真实工具的浏览与执行。
//!
//! 设计原则（不再套壳）：
//! - 工具的真实执行逻辑由宿主内置（文件、终端、时间等真实能力），
//!   `invoke` **真实执行**并返回真实结果（文件内容、命令 stdout、退出码），
//!   绝不返回假成功的壳。
//! - 插件通过 `core.tools.list` 浏览可用工具、`core.tools.invoke` 真实调用。
//! - 插件无法注入「自定义 Rust 逻辑函数」——宿主不接受外部可执行代码注入，
//!   插件的专有逻辑走插件系统自身（python/js 等运行时），tools 只负责把宿主
//!   能力暴露为可被 Agent 检索与调用的工具目录。

use std::collections::HashMap;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::json::Value;
use crate::shell::ShellSandbox;

/// 工具参数 schema（面向人读与 Agent 生成参数）。
#[derive(Debug, Clone)]
pub struct ToolParamSchema {
    pub name: String,
    pub param_type: String, // "string" | "number" | "boolean" | "object" | "array"
    pub description: String,
    pub required: bool,
    pub default: Option<Value>,
}

/// 工具处理函数：接收参数字典，返回真实结果。
pub type ToolFn = fn(&Value) -> Result<Value, String>;

/// 一个真实工具。
#[derive(Debug, Clone)]
pub struct ToolDef {
    pub name: String,
    pub description: String,
    params: Vec<ToolParamSchema>,
    handler: ToolFn,
}

impl ToolDef {
    pub fn new(
        name: impl Into<String>,
        description: impl Into<String>,
        params: Vec<ToolParamSchema>,
        handler: ToolFn,
    ) -> Self {
        Self {
            name: name.into(),
            description: description.into(),
            params,
            handler,
        }
    }

    pub fn param_schemas(&self) -> &[ToolParamSchema] {
        &self.params
    }
}

/// 工具调用沙箱（白名单控制 + 真实执行）。
#[derive(Debug, Clone)]
pub struct ToolSandbox {
    tools: HashMap<String, ToolDef>,
    /// 允许调用的工具白名单（空 = 全部允许）。
    allowed_tools: Vec<String>,
}

impl Default for ToolSandbox {
    fn default() -> Self { Self::new() }
}

impl ToolSandbox {
    pub fn new() -> Self {
        let mut s = Self {
            tools: HashMap::new(),
            allowed_tools: Vec::new(),
        };
        s.register_builtins();
        s
    }

    fn register_builtins(&mut self) {
        let mut add = |def: ToolDef| {
            self.tools.insert(def.name.clone(), def);
        };
        let str_param = |name: &str, desc: &str, required: bool| ToolParamSchema {
            name: name.to_string(),
            param_type: "string".to_string(),
            description: desc.to_string(),
            required,
            default: None,
        };

        add(ToolDef::new(
            "file.read_text",
            "读取文件文本内容（真实）。参数：path。",
            vec![str_param("path", "要读取的文件路径", true)],
            tool_file_read_text,
        ));
        add(ToolDef::new(
            "file.write_text",
            "写入文本到文件（真实）。参数：path, content。",
            vec![
                str_param("path", "文件路径", true),
                str_param("content", "要写入的文本", true),
            ],
            tool_file_write_text,
        ));
        add(ToolDef::new(
            "file.delete",
            "删除文件（真实）。参数：path。",
            vec![str_param("path", "要删除的文件路径", true)],
            tool_file_delete,
        ));
        add(ToolDef::new(
            "shell.run",
            "在系统终端真实执行命令并返回输出。参数：command（仅支持 ASCII 输出）。",
            vec![str_param("command", "要执行的命令（如 dir /b）", true)],
            tool_shell_run,
        ));
        add(ToolDef::new(
            "time.now",
            "返回当前日期时间（真实）：本地格式化时间（含时区）+ Unix 秒 + UTC ISO。无参数。一次调用即可获取完整的『现在几点』，无需再换算。",
            vec![],
            tool_time_now,
        ));
        add(ToolDef::new(
            "echo",
            "原样返回传入参数（调试辅助，非伪造结果）。参数：text。",
            vec![str_param("text", "任意文本", true)],
            tool_echo,
        ));
        // ── 对齐 K70 的自包含系统/文件工具 ──
        add(ToolDef::new(
            "fs.list_dir",
            "列出目录下的条目（文件/目录）。参数：path。",
            vec![str_param("path", "目录绝对路径", true)],
            tool_fs_list_dir,
        ));
        add(ToolDef::new(
            "sys.list_processes",
            "列出当前所有进程（PID/名称），可按关键词过滤。参数：filter（可选）。",
            vec![str_param("filter", "可选，按名称关键词过滤", false)],
            tool_sys_list_processes,
        ));
        add(ToolDef::new(
            "sys.kill_process",
            "结束指定进程。参数：pid 或 name（至少一个）。",
            vec![
                ToolParamSchema {
                    name: "pid".into(),
                    param_type: "number".into(),
                    description: "进程 PID（可选）".into(),
                    required: false,
                    default: None,
                },
                str_param("name", "进程名，如 notepad（可选）", false),
            ],
            tool_sys_kill_process,
        ));
        add(ToolDef::new(
            "sys.system_info",
            "查看系统信息（操作系统/版本/主机名）。无参数。",
            vec![],
            tool_sys_system_info,
        ));
        add(ToolDef::new(
            "fs.open",
            "用系统默认程序打开文件/目录/URL（中文路径可靠）。参数：path。",
            vec![str_param("path", "文件/目录/URL 绝对路径", true)],
            tool_fs_open,
        ));
    }

    /// 注册一个工具（供宿主内部装配；插件侧不开放自定义处理函数）。
    pub fn register(&mut self, def: ToolDef) {
        self.tools.insert(def.name.clone(), def);
    }

    /// 允许调用指定工具（白名单）。
    pub fn allow_tool(mut self, name: impl Into<String>) -> Self {
        self.allowed_tools.push(name.into());
        self
    }

    /// 列出所有可用工具（真实目录）。
    pub fn list_tools(&self) -> Vec<&ToolDef> {
        self.tools.values().collect()
    }

    pub fn get_tool(&self, name: &str) -> Result<&ToolDef, String> {
        self.tools
            .get(name)
            .ok_or_else(|| format!("工具不存在: {name}"))
    }

    fn check_allowed(&self, name: &str) -> Result<(), String> {
        if self.allowed_tools.is_empty() {
            return Ok(());
        }
        if !self.allowed_tools.iter().any(|a| a == name) {
            return Err(format!("工具不在允许列表: {name}"));
        }
        Ok(())
    }

    /// 真实执行一个工具并返回真实结果。
    pub fn invoke(&mut self, name: &str, args: &Value) -> Result<Value, String> {
        self.check_allowed(name)?;
        let tool = self.get_tool(name)?.clone();
        (tool.handler)(args)
    }
}

// ─── 内置真实工具实现 ─────────────────────────────────────────────────────

fn tool_file_read_text(args: &Value) -> Result<Value, String> {
    let path = args.get("path").and_then(|v| v.as_str()).ok_or("缺少 path 参数")?;
    let content = std::fs::read_to_string(path).map_err(|e| format!("读取文件失败: {e}"))?;
    Ok(Value::Obj(vec![("content".into(), Value::Str(content))]))
}

fn tool_file_write_text(args: &Value) -> Result<Value, String> {
    let path = args.get("path").and_then(|v| v.as_str()).ok_or("缺少 path 参数")?;
    let content = args.get("content").and_then(|v| v.as_str()).ok_or("缺少 content 参数")?;
    std::fs::write(path, content).map_err(|e| format!("写入文件失败: {e}"))?;
    Ok(Value::Obj(vec![("status".into(), Value::Str("written".into()))]))
}

fn tool_file_delete(args: &Value) -> Result<Value, String> {
    let path = args.get("path").and_then(|v| v.as_str()).ok_or("缺少 path 参数")?;
    std::fs::remove_file(path).map_err(|e| format!("删除失败: {e}"))?;
    Ok(Value::Obj(vec![("status".into(), Value::Str("deleted".into()))]))
}

fn tool_shell_run(args: &Value) -> Result<Value, String> {
    let command = args.get("command").and_then(|v| v.as_str()).ok_or("缺少 command 参数")?;
    let sb = ShellSandbox::new().with_timeout(15000);
    let result = sb.run("cmd", &["/C", command], Some(15000))?;
    Ok(Value::Obj(vec![
        ("exit_code".into(), Value::Num(result.exit_code as f64)),
        ("stdout".into(), Value::Str(result.stdout)),
        ("stderr".into(), Value::Str(result.stderr)),
        ("duration_ms".into(), Value::Num(result.duration_ms as f64)),
    ]))
}

fn tool_time_now(_args: &Value) -> Result<Value, String> {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    // 用 PowerShell 取本地格式化时间（含原生时区偏移，如 2026-08-30 14:23:45 +08）。
    // 失败则降级为 UTC ISO（纯 std 计算），保证任何情况下都返回可读日期时间。
    let local = match run_powershell("Get-Date -Format 'yyyy-MM-dd HH:mm:ss zz'", 8000) {
        Ok(s) => s.trim().trim_matches(['\r', '\n', '[', ']']).trim().to_string(),
        Err(_) => String::new(),
    };
    let mut fields = vec![
        ("unix".into(), Value::Num(secs as f64)),
        ("iso_utc".into(), Value::Str(format_utc_iso(secs))),
        ("kind".into(), Value::Str("time".into())),
    ];
    if !local.is_empty() {
        fields.push(("local".into(), Value::Str(local)));
    }
    Ok(Value::Obj(fields))
}

/// 从 Unix 秒数计算 UTC ISO 字符串（纯 std，无外部依赖）。
fn format_utc_iso(secs: u64) -> String {
    let days = (secs / 86_400) as i64;
    let rem = secs % 86_400;
    let h = rem / 3_600;
    let m = (rem % 3_600) / 60;
    let s = rem % 60;
    let (y, mo, d) = civil_from_days(days);
    format!("{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z", y, mo, d, h, m, s)
}

/// 天数 → 公历 (year, month, day)，Howard Hinnant civil_from_days 标准算法。
fn civil_from_days(mut z: i64) -> (i64, u32, u32) {
    z += 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    let y = if m <= 2 { y + 1 } else { y };
    (y, m, d)
}

fn tool_echo(args: &Value) -> Result<Value, String> {
    let text = args.get("text").cloned().unwrap_or(Value::Str(String::new()));
    Ok(Value::Obj(vec![("echo".into(), text)]))
}

// ─── 对齐 K70：补齐自包含、真实可执行的系统/文件工具 ───────────────────────
// （list_processes / kill_process / system_info / open 用 PowerShell 经本地
//  ShellSandbox 执行真实系统操作，与模型 function calling 仅靠 name/args 对接，
//  handler 不再依赖任何 chat 上下文，卸载即与 Agent 解耦，符合膜原则。）

fn tool_fs_list_dir(args: &Value) -> Result<Value, String> {
    let path = args.get("path").and_then(|v| v.as_str()).ok_or("缺少 path 参数")?;
    let mut items: Vec<String> = Vec::new();
    let rd = std::fs::read_dir(path).map_err(|e| format!("打开目录失败: {e}"))?;
    for entry in rd {
        let e = entry.map_err(|e| format!("读取目录项失败: {e}"))?;
        let is_dir = e.file_type().ok().map(|t| t.is_dir()).unwrap_or(false);
        let kind = if is_dir { "DIR" } else { "FILE" };
        items.push(format!("[{}] {}", kind, e.file_name().to_string_lossy()));
    }
    items.sort();
    let arr: Vec<Value> = items.into_iter().map(Value::Str).collect();
    Ok(Value::Obj(vec![("items".into(), Value::Arr(arr))]))
}

fn tool_sys_list_processes(args: &Value) -> Result<Value, String> {
    let filter = args.get("filter").and_then(|v| v.as_str()).unwrap_or("").trim().to_lowercase();
    let where_clause = if filter.is_empty() {
        String::new()
    } else {
        format!(" | Where-Object {{ $_.ProcessName -like '*{filter}*' }}")
    };
    let script = format!(
        "Get-Process{wc} | Select-Object Id,ProcessName | Sort-Object Id | Format-Table -HideTableHeaders | Out-String -Width 200",
        wc = where_clause
    );
    let out = run_powershell(&script, 20000)?;
    Ok(Value::Obj(vec![("processes".into(), Value::Str(out))]))
}

fn tool_sys_kill_process(args: &Value) -> Result<Value, String> {
    let pid = args.get("pid").and_then(|v| v.as_u64());
    let name = args.get("name").and_then(|v| v.as_str()).map(|s| s.to_string());
    let script = if let Some(pid) = pid {
        format!("Stop-Process -Id {pid} -Force -ErrorAction Stop; '已结束进程 PID: {pid}'")
    } else if let Some(name) = name {
        format!("Stop-Process -Name '{name}' -Force -ErrorAction Stop; '已结束进程: {name}'")
    } else {
        return Err("kill 需要 pid 或 name 参数".into());
    };
    let out = run_powershell(&script, 20000)?;
    Ok(Value::Obj(vec![("result".into(), Value::Str(out))]))
}

fn tool_sys_system_info(_args: &Value) -> Result<Value, String> {
    let script = "Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture | Format-List | Out-String -Width 160; 'HostName: ' + $env:COMPUTERNAME";
    let out = run_powershell(script, 30000)?;
    Ok(Value::Obj(vec![("info".into(), Value::Str(out))]))
}

fn tool_fs_open(args: &Value) -> Result<Value, String> {
    let path = args.get("path").and_then(|v| v.as_str()).ok_or("缺少 path 参数")?;
    // 单引号包裹整条路径，规避 cmd 对中文路径的代码页解析问题。
    let escaped = path.replace('\'', "''");
    let script = format!("Start-Process -FilePath '{escaped}' -ErrorAction Stop");
    let out = run_powershell(&script, 20000)?;
    let tail = if out.trim().is_empty() {
        format!("已用系统默认程序打开: {path}")
    } else {
        format!("打开失败: {}", out.trim())
    };
    Ok(Value::Obj(vec![("result".into(), Value::Str(tail))]))
}

/// 用本地 ShellSandbox 执行 PowerShell 并取 stdout+stderr 文本（带超时）。
fn run_powershell(script: &str, timeout_ms: u64) -> Result<String, String> {
    let sb = ShellSandbox::new().with_timeout(timeout_ms);
    let r = sb.run("powershell", &["-NoProfile", "-NonInteractive", "-Command", script], Some(timeout_ms))?;
    let mut out = r.stdout;
    if !r.stderr.is_empty() {
        out.push_str("\n[stderr] ");
        out.push_str(&r.stderr);
    }
    Ok(out)
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    sandbox: &mut ToolSandbox,
    method: &str,
    params: &Value,
) -> Result<Value, String> {
    match method {
        "list" => {
            let tools: Vec<Value> = sandbox
                .list_tools()
                .iter()
                .map(|t| {
                    let params_arr: Vec<Value> = t
                        .param_schemas()
                        .iter()
                        .map(|p| {
                            Value::Obj(vec![
                                ("name".into(), Value::Str(p.name.clone())),
                                ("type".into(), Value::Str(p.param_type.clone())),
                                ("description".into(), Value::Str(p.description.clone())),
                                ("required".into(), Value::Bool(p.required)),
                            ])
                        })
                        .collect();
                    Value::Obj(vec![
                        ("name".into(), Value::Str(t.name.clone())),
                        ("description".into(), Value::Str(t.description.clone())),
                        ("params".into(), Value::Arr(params_arr)),
                    ])
                })
                .collect();
            Ok(Value::Obj(vec![("tools".into(), Value::Arr(tools))]))
        }
        "invoke" => {
            let name = params
                .get("name")
                .and_then(|v| v.as_str())
                .ok_or("缺少 name 字段")?;
            let args = params
                .get("args")
                .cloned()
                .unwrap_or(Value::Obj(vec![]));
            sandbox.invoke(name, &args)
        }
        "register" => {
            // 插件不能注入自定义处理函数；真实工具一律由宿主内置注册。
            Err("工具处理函数必须由宿主内置提供，插件不能动态注册自定义逻辑；请使用 core.tools.list / invoke 调用已有真实工具".to_string())
        }
        _ => Err(format!("未知工具操作: {method}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn list_returns_real_builtin_tools() {
        let sb = ToolSandbox::new();
        let tools = sb.list_tools();
        assert!(
            tools.iter().any(|t| t.name == "file.read_text"),
            "内置真实工具应可被列出"
        );
    }

    #[test]
    fn invoke_reads_real_file() {
        let path = std::env::temp_dir().join("y30_tool_read_test.txt");
        std::fs::write(&path, "hello from tool").unwrap();
        let mut sb = ToolSandbox::new();
        let args = Value::Obj(vec![("path".into(), Value::Str(path.to_string_lossy().into_owned()))]);
        let out = sb.invoke("file.read_text", &args).unwrap();
        let content = out.get("content").and_then(|v| v.as_str()).unwrap_or("");
        assert_eq!(content, "hello from tool");
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn invoke_echo_returns_input() {
        let mut sb = ToolSandbox::new();
        let args = Value::Obj(vec![("text".into(), Value::Str("hi".into()))]);
        let out = sb.invoke("echo", &args).unwrap();
        assert_eq!(out.get("echo").and_then(|v| v.as_str()), Some("hi"));
    }

    #[test]
    fn allow_tool_gates_others() {
        let mut sb = ToolSandbox::new().allow_tool("echo");
        assert!(sb.invoke("echo", &Value::Obj(vec![])).is_ok());
        assert!(sb.invoke("file.read_text", &Value::Obj(vec![])).is_err());
    }

    #[test]
    fn unknown_tool_is_error() {
        let mut sb = ToolSandbox::new();
        assert!(sb.invoke("no_such_tool", &Value::Obj(vec![])).is_err());
    }
}