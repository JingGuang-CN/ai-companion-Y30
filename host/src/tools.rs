use std::collections::HashMap;
use std::time::{SystemTime, UNIX_EPOCH};

use crate::json::Value;
use crate::shell::ShellSandbox;

#[derive(Debug, Clone)]
pub struct ToolParamSchema {
    pub name: String,
    pub param_type: String, // "string" | "number" | "boolean" | "object" | "array"
    pub description: String,
    pub required: bool,
    pub default: Option<Value>,
}

pub type ToolFn = fn(&Value) -> Result<Value, String>;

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

#[derive(Debug, Clone)]
pub struct ToolSandbox {
    tools: HashMap<String, ToolDef>,
    allowed_tools: Vec<String>,
}

impl Default for ToolSandbox {
    fn default() -> Self {
        Self::new()
    }
}

impl ToolSandbox {
    pub fn new() -> Self {
        let mut sandbox = Self {
            tools: HashMap::new(),
            allowed_tools: Vec::new(),
        };
        sandbox.register_builtins();
        sandbox
    }

    fn register_builtins(&mut self) {
        let mut add = |def: ToolDef| {
            self.tools.insert(def.name.clone(), def);
        };
        let str_param = |name: &str, description: &str, required: bool| ToolParamSchema {
            name: name.to_string(),
            param_type: "string".to_string(),
            description: description.to_string(),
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

    pub fn register(&mut self, def: ToolDef) {
        self.tools.insert(def.name.clone(), def);
    }

    pub fn allow_tool(mut self, name: impl Into<String>) -> Self {
        self.allowed_tools.push(name.into());
        self
    }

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
        if !self.allowed_tools.iter().any(|allowed| allowed == name) {
            return Err(format!("工具不在允许列表: {name}"));
        }
        Ok(())
    }

    pub fn invoke(&mut self, name: &str, args: &Value) -> Result<Value, String> {
        self.check_allowed(name)?;
        let tool = self.get_tool(name)?.clone();
        (tool.handler)(args)
    }
}

fn tool_file_read_text(args: &Value) -> Result<Value, String> {
    let path = args
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 参数")?;
    let content = std::fs::read_to_string(path).map_err(|e| format!("读取文件失败: {e}"))?;
    Ok(Value::Obj(vec![("content".into(), Value::Str(content))]))
}

fn tool_file_write_text(args: &Value) -> Result<Value, String> {
    let path = args
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 参数")?;
    let content = args
        .get("content")
        .and_then(|v| v.as_str())
        .ok_or("缺少 content 参数")?;
    std::fs::write(path, content).map_err(|e| format!("写入文件失败: {e}"))?;
    Ok(Value::Obj(vec![(
        "status".into(),
        Value::Str("written".into()),
    )]))
}

fn tool_file_delete(args: &Value) -> Result<Value, String> {
    let path = args
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 参数")?;
    std::fs::remove_file(path).map_err(|e| format!("删除失败: {e}"))?;
    Ok(Value::Obj(vec![(
        "status".into(),
        Value::Str("deleted".into()),
    )]))
}

fn tool_shell_run(args: &Value) -> Result<Value, String> {
    let command = args
        .get("command")
        .and_then(|v| v.as_str())
        .ok_or("缺少 command 参数")?;
    let sandbox = ShellSandbox::new().with_timeout(15000);
    let result = sandbox.run("cmd", &["/C", command], Some(15000))?;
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
        .map(|duration| duration.as_secs())
        .unwrap_or(0);
    let local = match run_powershell("Get-Date -Format 'yyyy-MM-dd HH:mm:ss zz'", 8000) {
        Ok(output) => output
            .trim()
            .trim_matches(['\r', '\n', '[', ']'])
            .trim()
            .to_string(),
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

fn format_utc_iso(unix_seconds: u64) -> String {
    let days = (unix_seconds / 86_400) as i64;
    let remaining_seconds = unix_seconds % 86_400;
    let hours = remaining_seconds / 3_600;
    let minutes = (remaining_seconds % 3_600) / 60;
    let seconds = remaining_seconds % 60;
    let (year, month, day) = civil_from_days(days);
    format!(
        "{:04}-{:02}-{:02}T{:02}:{:02}:{:02}Z",
        year, month, day, hours, minutes, seconds
    )
}

fn civil_from_days(mut days: i64) -> (i64, u32, u32) {
    days += 719_468;
    let era = if days >= 0 { days } else { days - 146_096 } / 146_097;
    let day_of_era = (days - era * 146_097) as u64;
    let year_of_era =
        (day_of_era - day_of_era / 1_460 + day_of_era / 36_524 - day_of_era / 146_096) / 365;
    let year = year_of_era as i64 + era * 400;
    let day_of_year = day_of_era - (365 * year_of_era + year_of_era / 4 - year_of_era / 100);
    let month_prime = (5 * day_of_year + 2) / 153;
    let day = (day_of_year - (153 * month_prime + 2) / 5 + 1) as u32;
    let month = if month_prime < 10 {
        month_prime + 3
    } else {
        month_prime - 9
    } as u32;
    let year = if month <= 2 { year + 1 } else { year };
    (year, month, day)
}

fn tool_echo(args: &Value) -> Result<Value, String> {
    let text = args
        .get("text")
        .cloned()
        .unwrap_or(Value::Str(String::new()));
    Ok(Value::Obj(vec![("echo".into(), text)]))
}

fn tool_fs_list_dir(args: &Value) -> Result<Value, String> {
    let path = args
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 参数")?;
    let mut items: Vec<String> = Vec::new();
    let entries = std::fs::read_dir(path).map_err(|e| format!("打开目录失败: {e}"))?;
    for entry in entries {
        let dir_entry = entry.map_err(|e| format!("读取目录项失败: {e}"))?;
        let is_dir = dir_entry
            .file_type()
            .ok()
            .map(|file_type| file_type.is_dir())
            .unwrap_or(false);
        let kind = if is_dir { "DIR" } else { "FILE" };
        items.push(format!(
            "[{}] {}",
            kind,
            dir_entry.file_name().to_string_lossy()
        ));
    }
    items.sort();
    let values: Vec<Value> = items.into_iter().map(Value::Str).collect();
    Ok(Value::Obj(vec![("items".into(), Value::Arr(values))]))
}

fn tool_sys_list_processes(args: &Value) -> Result<Value, String> {
    let filter = args
        .get("filter")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .trim()
        .to_lowercase();
    let where_clause = if filter.is_empty() {
        String::new()
    } else {
        format!(" | Where-Object {{ $_.ProcessName -like '*{filter}*' }}")
    };
    let script = format!(
        "Get-Process{where_clause} | Select-Object Id,ProcessName | Sort-Object Id | Format-Table -HideTableHeaders | Out-String -Width 200"
    );
    let output = run_powershell(&script, 20000)?;
    Ok(Value::Obj(vec![("processes".into(), Value::Str(output))]))
}

fn tool_sys_kill_process(args: &Value) -> Result<Value, String> {
    let pid = args.get("pid").and_then(|v| v.as_u64());
    let name = args
        .get("name")
        .and_then(|v| v.as_str())
        .map(|text| text.to_string());
    let script = if let Some(pid) = pid {
        format!("Stop-Process -Id {pid} -Force -ErrorAction Stop; '已结束进程 PID: {pid}'")
    } else if let Some(name) = name {
        format!("Stop-Process -Name '{name}' -Force -ErrorAction Stop; '已结束进程: {name}'")
    } else {
        return Err("kill 需要 pid 或 name 参数".into());
    };
    let output = run_powershell(&script, 20000)?;
    Ok(Value::Obj(vec![("result".into(), Value::Str(output))]))
}

fn tool_sys_system_info(_args: &Value) -> Result<Value, String> {
    let script = "Get-CimInstance Win32_OperatingSystem | Select-Object Caption,Version,OSArchitecture | Format-List | Out-String -Width 160; 'HostName: ' + $env:COMPUTERNAME";
    let output = run_powershell(script, 30000)?;
    Ok(Value::Obj(vec![("info".into(), Value::Str(output))]))
}

fn tool_fs_open(args: &Value) -> Result<Value, String> {
    let path = args
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 参数")?;
    let escaped = path.replace('\'', "''");
    let script = format!("Start-Process -FilePath '{escaped}' -ErrorAction Stop");
    let output = run_powershell(&script, 20000)?;
    let message = if output.trim().is_empty() {
        format!("已用系统默认程序打开: {path}")
    } else {
        format!("打开失败: {}", output.trim())
    };
    Ok(Value::Obj(vec![("result".into(), Value::Str(message))]))
}

fn run_powershell(script: &str, timeout_ms: u64) -> Result<String, String> {
    let sandbox = ShellSandbox::new().with_timeout(timeout_ms);
    let result = sandbox.run(
        "powershell",
        &["-NoProfile", "-NonInteractive", "-Command", script],
        Some(timeout_ms),
    )?;
    let mut output = result.stdout;
    if !result.stderr.is_empty() {
        output.push_str("\n[stderr] ");
        output.push_str(&result.stderr);
    }
    Ok(output)
}

pub fn invoke(sandbox: &mut ToolSandbox, method: &str, params: &Value) -> Result<Value, String> {
    match method {
        "list" => {
            let tools: Vec<Value> = sandbox
                .list_tools()
                .iter()
                .map(|tool| {
                    let param_values: Vec<Value> = tool
                        .param_schemas()
                        .iter()
                        .map(|param| {
                            Value::Obj(vec![
                                ("name".into(), Value::Str(param.name.clone())),
                                ("type".into(), Value::Str(param.param_type.clone())),
                                ("description".into(), Value::Str(param.description.clone())),
                                ("required".into(), Value::Bool(param.required)),
                            ])
                        })
                        .collect();
                    Value::Obj(vec![
                        ("name".into(), Value::Str(tool.name.clone())),
                        ("description".into(), Value::Str(tool.description.clone())),
                        ("params".into(), Value::Arr(param_values)),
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
        let sandbox = ToolSandbox::new();
        let tools = sandbox.list_tools();
        assert!(
            tools.iter().any(|tool| tool.name == "file.read_text"),
            "内置真实工具应可被列出"
        );
    }

    #[test]
    fn invoke_reads_real_file() {
        let path = std::env::temp_dir().join("yoruprism_tool_read_test.txt");
        std::fs::write(&path, "hello from tool").unwrap();
        let mut sandbox = ToolSandbox::new();
        let args = Value::Obj(vec![(
            "path".into(),
            Value::Str(path.to_string_lossy().into_owned()),
        )]);
        let output = sandbox.invoke("file.read_text", &args).unwrap();
        let content = output.get("content").and_then(|v| v.as_str()).unwrap_or("");
        assert_eq!(content, "hello from tool");
        let _ = std::fs::remove_file(&path);
    }

    #[test]
    fn invoke_echo_returns_input() {
        let mut sandbox = ToolSandbox::new();
        let args = Value::Obj(vec![("text".into(), Value::Str("hi".into()))]);
        let output = sandbox.invoke("echo", &args).unwrap();
        assert_eq!(output.get("echo").and_then(|v| v.as_str()), Some("hi"));
    }

    #[test]
    fn allow_tool_gates_others() {
        let mut sandbox = ToolSandbox::new().allow_tool("echo");
        assert!(sandbox.invoke("echo", &Value::Obj(vec![])).is_ok());
        assert!(sandbox
            .invoke("file.read_text", &Value::Obj(vec![]))
            .is_err());
    }

    #[test]
    fn unknown_tool_is_error() {
        let mut sandbox = ToolSandbox::new();
        assert!(sandbox.invoke("no_such_tool", &Value::Obj(vec![])).is_err());
    }
}
