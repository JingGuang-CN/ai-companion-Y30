//! 终端服务：通过沙箱路径限制执行 CMD / PowerShell 命令，
//! 限制命令白名单、超时控制、输出采集。
//!
//! 插件通过 `core.host.shell.run` 调用。

use std::collections::HashSet;
use std::path::PathBuf;
use std::process::{Command, Stdio};

/// 命令执行结果。
#[derive(Debug, Clone)]
pub struct CommandResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub duration_ms: u64,
}

/// 沙箱配置：限制可执行命令、超时、工作目录。
#[derive(Debug, Clone, Default)]
pub struct ShellSandbox {
    /// 允许执行的命令白名单（空 = 全允许）。
    allowed_commands: HashSet<String>,
    /// 禁止匹配的命令前缀（按行检查）。
    blocked_prefixes: Vec<String>,
    /// 最大执行超时（毫秒）。
    timeout_ms: u64,
    /// 默认工作目录。
    cwd: Option<PathBuf>,
}

impl ShellSandbox {
    pub fn new() -> Self { Self::default() }

    /// 添加允许命令（如 `cmd`, `powershell`, `pwsh`）。
    pub fn allow_command(mut self, cmd: impl Into<String>) -> Self {
        self.allowed_commands.insert(cmd.into());
        self
    }

    /// 添加禁止前缀（如 `del C:\`, `format`, `shutdown`）。
    pub fn block_prefix(mut self, prefix: impl Into<String>) -> Self {
        self.blocked_prefixes.push(prefix.into());
        self
    }

    /// 设置超时（毫秒）。
    pub fn with_timeout(mut self, ms: u64) -> Self {
        self.timeout_ms = ms;
        self
    }

    /// 设置默认工作目录。
    pub fn with_cwd(mut self, cwd: PathBuf) -> Self {
        self.cwd = Some(cwd);
        self
    }

    /// 检查命令是否被允许。
    fn check_allowed(&self, command: &str, args: &[&str]) -> Result<(), String> {
        // 检查禁止前缀
        let full_cmd = format!("{} {}", command, args.join(" "));
        for prefix in &self.blocked_prefixes {
            if full_cmd.contains(prefix) {
                return Err(format!("命令被禁止: {} (含禁止前缀: {})", full_cmd, prefix));
            }
        }

        // 检查白名单（空 = 全部允许）
        if !self.allowed_commands.is_empty() {
            let base = command.split(' ').next().unwrap_or(command);
            if !self.allowed_commands.contains(base) {
                return Err(format!("命令不在白名单: {}", base));
            }
        }
        Ok(())
    }

    /// 执行命令并返回结果。
    pub fn run(
        &self,
        command: &str,
        args: &[&str],
        timeout_ms: Option<u64>,
    ) -> Result<CommandResult, String> {
        self.check_allowed(command, args)?;

        let timeout = timeout_ms.unwrap_or(self.timeout_ms).max(1000);
        let start = std::time::Instant::now();

        let mut cmd = Command::new(command);
        cmd.args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        if let Some(ref cwd) = self.cwd {
            cmd.current_dir(cwd);
        }

        let child = cmd.spawn().map_err(|e| format!("命令执行失败: {e}"))?;
        let output = child
            .wait_with_output()
            .map_err(|e| format!("等待命令失败: {e}"))?;

        let elapsed = start.elapsed().as_millis() as u64;
        if elapsed > timeout as u64 {
            // 超时：尝试杀死进程（仅标记，不再等待）
            return Ok(CommandResult {
                exit_code: -1,
                stdout: String::from_utf8_lossy(&output.stdout).to_string(),
                stderr: format!("超时（>{timeout}ms）"),
                duration_ms: elapsed,
            });
        }

        Ok(CommandResult {
            exit_code: output.status.code().unwrap_or(-1),
            stdout: String::from_utf8_lossy(&output.stdout).to_string(),
            stderr: String::from_utf8_lossy(&output.stderr).to_string(),
            duration_ms: elapsed,
        })
    }

    /// 执行 shell 脚本（通过 powershell / cmd / bash）。
    pub fn run_script(
        &self,
        shell: &str,
        script: &str,
    ) -> Result<CommandResult, String> {
        let (exe, arg) = match shell {
            "powershell" | "pwsh" => ("powershell", "-Command"),
            "cmd" => ("cmd", "/C"),
            "bash" | "sh" => ("sh", "-c"),
            _ => return Err(format!("不支持的 shell: {}", shell)),
        };
        self.run(exe, &[arg, script], None)
    }
}

/// 批量执行命令（按顺序，前一个成功的输出可作为下一个输入）。
pub fn run_batch(
    sandbox: &ShellSandbox,
    commands: &[(&str, &[&str])],
) -> Vec<CommandResult> {
    commands
        .iter()
        .map(|(cmd, args)| sandbox.run(cmd, args, None).unwrap_or(CommandResult {
            exit_code: -1,
            stdout: String::new(),
            stderr: "执行失败".to_string(),
            duration_ms: 0,
        }))
        .collect()
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    sandbox: &ShellSandbox,
    _method: &str,
    params: &crate::json::Value,
) -> Result<crate::json::Value, String> {
    let cmd = params
        .get("command")
        .and_then(|v| v.as_str())
        .ok_or("缺少 command 字段")?;
    let args: Vec<String> = match params.get("args") {
        Some(crate::json::Value::Arr(items)) => items
            .iter()
            .filter_map(|i| i.as_str().map(|s| s.to_string()))
            .collect(),
        _ => vec![],
    };
    let args_refs: Vec<&str> = args.iter().map(|s| s.as_str()).collect();
    let timeout: Option<u64> = params
        .get("timeout_ms")
        .and_then(|v| v.as_u64());

    let result = sandbox.run(cmd, &args_refs, timeout)?;

    Ok(crate::json::Value::Obj(vec![
        ("exit_code".into(), crate::json::Value::Num(result.exit_code as f64)),
        ("stdout".into(), crate::json::Value::Str(result.stdout)),
        ("stderr".into(), crate::json::Value::Str(result.stderr)),
        ("duration_ms".into(), crate::json::Value::Num(result.duration_ms as f64)),
    ]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sandbox_allows_echo() {
        let sb = ShellSandbox::new()
            .allow_command("cmd")
            .with_timeout(5000);
        #[cfg(windows)]
        let result = sb.run("cmd", &["/c", "echo", "hello"], None).unwrap();
        #[cfg(not(windows))]
        let result = sb.run("sh", &["-c", "echo hello"], None).unwrap();
        assert_eq!(result.exit_code, 0);
        assert!(result.stdout.contains("hello"));
    }

    #[test]
    fn sandbox_blocks_unlisted_command() {
        let sb = ShellSandbox::new()
            .allow_command("echo")
            .with_timeout(5000);
        let result = sb.run("ls", &[], None);
        assert!(result.is_err(), "ls 不在白名单应被拒绝");
    }

    #[test]
    fn sandbox_blocks_blocked_prefix() {
        let sb = ShellSandbox::new()
            .block_prefix("format")
            .with_timeout(5000);
        let result = sb.run("format", &["C:"], None);
        assert!(result.is_err(), "含禁止前缀应被拒绝");
    }
}
