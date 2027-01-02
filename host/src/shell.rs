use std::collections::HashSet;
use std::path::PathBuf;
use std::process::{Command, Stdio};

#[derive(Debug, Clone)]
pub struct CommandResult {
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Default)]
pub struct ShellSandbox {
    allowed_commands: HashSet<String>,
    blocked_prefixes: Vec<String>,
    timeout_ms: u64,
    cwd: Option<PathBuf>,
}

impl ShellSandbox {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn allow_command(mut self, command: impl Into<String>) -> Self {
        self.allowed_commands.insert(command.into());
        self
    }

    pub fn block_prefix(mut self, prefix: impl Into<String>) -> Self {
        self.blocked_prefixes.push(prefix.into());
        self
    }

    pub fn with_timeout(mut self, ms: u64) -> Self {
        self.timeout_ms = ms;
        self
    }

    pub fn with_cwd(mut self, cwd: PathBuf) -> Self {
        self.cwd = Some(cwd);
        self
    }

    fn check_allowed(&self, command: &str, args: &[&str]) -> Result<(), String> {
        let full_command = format!("{} {}", command, args.join(" "));
        for prefix in &self.blocked_prefixes {
            if full_command.contains(prefix) {
                return Err(format!(
                    "命令被禁止: {} (含禁止前缀: {})",
                    full_command, prefix
                ));
            }
        }

        if !self.allowed_commands.is_empty() {
            let base = command.split(' ').next().unwrap_or(command);
            if !self.allowed_commands.contains(base) {
                return Err(format!("命令不在白名单: {}", base));
            }
        }
        Ok(())
    }

    pub fn run(
        &self,
        command: &str,
        args: &[&str],
        timeout_ms: Option<u64>,
    ) -> Result<CommandResult, String> {
        self.check_allowed(command, args)?;

        let timeout = timeout_ms.unwrap_or(self.timeout_ms).max(1000);
        let start = std::time::Instant::now();

        let mut process = Command::new(command);
        process
            .args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        if let Some(ref cwd) = self.cwd {
            process.current_dir(cwd);
        }

        let child = process.spawn().map_err(|e| format!("命令执行失败: {e}"))?;
        let output = child
            .wait_with_output()
            .map_err(|e| format!("等待命令失败: {e}"))?;

        let elapsed = start.elapsed().as_millis() as u64;
        if elapsed > timeout {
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

    pub fn run_script(&self, shell: &str, script: &str) -> Result<CommandResult, String> {
        let (executable, argument) = match shell {
            "powershell" | "pwsh" => ("powershell", "-Command"),
            "cmd" => ("cmd", "/C"),
            "bash" | "sh" => ("sh", "-c"),
            _ => return Err(format!("不支持的 shell: {}", shell)),
        };
        self.run(executable, &[argument, script], None)
    }
}

pub fn run_batch(sandbox: &ShellSandbox, commands: &[(&str, &[&str])]) -> Vec<CommandResult> {
    commands
        .iter()
        .map(|(command, args)| {
            sandbox.run(command, args, None).unwrap_or(CommandResult {
                exit_code: -1,
                stdout: String::new(),
                stderr: "执行失败".to_string(),
                duration_ms: 0,
            })
        })
        .collect()
}

pub fn invoke(
    sandbox: &ShellSandbox,
    _method: &str,
    params: &crate::json::Value,
) -> Result<crate::json::Value, String> {
    let command = params
        .get("command")
        .and_then(|v| v.as_str())
        .ok_or("缺少 command 字段")?;
    let args: Vec<String> = match params.get("args") {
        Some(crate::json::Value::Arr(items)) => items
            .iter()
            .filter_map(|item| item.as_str().map(|text| text.to_string()))
            .collect(),
        _ => vec![],
    };
    let args_refs: Vec<&str> = args.iter().map(|text| text.as_str()).collect();
    let timeout: Option<u64> = params.get("timeout_ms").and_then(|v| v.as_u64());

    let result = sandbox.run(command, &args_refs, timeout)?;

    Ok(crate::json::Value::Obj(vec![
        (
            "exit_code".into(),
            crate::json::Value::Num(result.exit_code as f64),
        ),
        ("stdout".into(), crate::json::Value::Str(result.stdout)),
        ("stderr".into(), crate::json::Value::Str(result.stderr)),
        (
            "duration_ms".into(),
            crate::json::Value::Num(result.duration_ms as f64),
        ),
    ]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sandbox_allows_echo() {
        let sandbox = ShellSandbox::new().allow_command("cmd").with_timeout(5000);
        #[cfg(windows)]
        let result = sandbox.run("cmd", &["/c", "echo", "hello"], None).unwrap();
        #[cfg(not(windows))]
        let result = sandbox.run("sh", &["-c", "echo hello"], None).unwrap();
        assert_eq!(result.exit_code, 0);
        assert!(result.stdout.contains("hello"));
    }

    #[test]
    fn sandbox_blocks_unlisted_command() {
        let sandbox = ShellSandbox::new().allow_command("echo").with_timeout(5000);
        let result = sandbox.run("ls", &[], None);
        assert!(result.is_err(), "ls 不在白名单应被拒绝");
    }

    #[test]
    fn sandbox_blocks_blocked_prefix() {
        let sandbox = ShellSandbox::new()
            .block_prefix("format")
            .with_timeout(5000);
        let result = sandbox.run("format", &["C:"], None);
        assert!(result.is_err(), "含禁止前缀应被拒绝");
    }
}
