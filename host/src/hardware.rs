//! 硬件服务：通过 Windows WMI / PnP 统一枚举整机真实硬件。
//!
//! 插件通过 `core.host.hardware.summary` 调用，返回本机已连接硬件的真实清单。
//!
//! 能力边界（来自探针实测）：
//! - WMI/PnP 层能枚举**所有**硬件（CPU/主板/内存/磁盘/GPU/网卡/USB/音频/摄像头等），
//!   与具体驱动无关，跨 Win10/11 统一；
//! - 但该层只能拿到**元数据**，拿不到实时媒体流（实时采集走前端 WebRTC，见 `device` 模块说明）。
//!
//! 编码处理：PowerShell stdout 重定向到管道时中文会乱码，因此一律将结果
//! 写入 UTF-8 临时文件再读回，与 `screen` 模块同套路。

use crate::json::Value;

/// 硬件服务沙箱（只读，无状态）：硬件元数据枚举不修改任何底层。
#[derive(Debug, Clone, Default)]
pub struct HardwareSandbox {}

impl HardwareSandbox {
    pub fn new() -> Self { Self::default() }

    /// 枚举整机真实硬件，返回扁平条目列表。
    pub fn summary(&self) -> Result<Vec<Value>, String> {
        let lines = enumerate_hardware_lines()?;
        let mut items = Vec::new();
        for line in lines {
            let mut parts = line.split('\t');
            let category = parts.next().unwrap_or("");
            let name = parts.next().unwrap_or("");
            let status = parts.next().unwrap_or("");
            if name.is_empty() {
                continue;
            }
            items.push(Value::Obj(vec![
                ("category".into(), Value::Str(category.to_string())),
                ("name".into(), Value::Str(name.to_string())),
                ("status".into(), Value::Str(status.to_string())),
            ]));
        }
        Ok(items)
    }
}

// ─── PowerShell 辅助 ──────────────────────────────────────────────────────
//
// 执行一段 PowerShell 并把结果写入临时文件，返回文件路径。读回由调用方负责。
fn run_powershell_to_file(script: &str) -> Result<std::path::PathBuf, String> {
    let mut path = std::env::temp_dir();
    let file_name = format!(
        "y30_hw_{}_{}.txt",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.subsec_nanos())
            .unwrap_or(0)
    );
    path.push(file_name);

    // 将脚本里的路径占位符替换为临时文件路径（正斜杠避免转义问题）。
    let escaped = path.to_string_lossy().replace('\\', "/");
    let script = script.replace("{{Y30_HW_PATH}}", &escaped);

    let status = std::process::Command::new("powershell")
        .arg("-NoProfile")
        .arg("-NonInteractive")
        .arg("-Command")
        .arg(&script)
        .status()
        .map(|s| s.success())
        .unwrap_or(false);

    if !status {
        return Err("硬件枚举失败（PowerShell）".to_string());
    }
    Ok(path)
}

/// 运行硬件枚举脚本，读回 UTF-8 行文本。
fn enumerate_hardware_lines() -> Result<Vec<String>, String> {
    let script = r#"
$sw = [System.IO.StreamWriter]::new('{{Y30_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
function WriteL($cat, $name, $status) { $sw.WriteLine("$cat`t$name`t$status") }
try { Get-CimInstance Win32_Processor | ForEach-Object { WriteL 'cpu' $_.Name 'OK' } } catch {}
try { Get-CimInstance Win32_BaseBoard | ForEach-Object { WriteL 'motherboard' ($_.Manufacturer + ' ' + $_.Product) 'OK' } } catch {}
try { Get-CimInstance Win32_PhysicalMemory | ForEach-Object { WriteL 'memory' ($_.Manufacturer + ' ' + $_.PartNumber + ' ' + [int]($_.Capacity/1GB) + 'GB') 'OK' } } catch {}
try { Get-CimInstance Win32_DiskDrive | ForEach-Object { WriteL 'disk' ($_.Model + ' ' + [int]($_.Size/1GB) + 'GB') 'OK' } } catch {}
try { Get-CimInstance Win32_VideoController | ForEach-Object { WriteL 'gpu' $_.Name 'OK' } } catch {}
try { Get-CimInstance Win32_NetworkAdapter -Filter "PhysicalAdapter = True" | ForEach-Object { WriteL 'network' $_.Name 'OK' } } catch {}
try { Get-PnpDevice -PresentOnly -Class MEDIA | Where-Object { $_.Status -eq 'OK' } | ForEach-Object { WriteL 'audio' $_.FriendlyName 'OK' } } catch {}
try { Get-PnpDevice -PresentOnly -Class Camera | Where-Object { $_.Status -eq 'OK' } | ForEach-Object { WriteL 'camera' $_.FriendlyName 'OK' } } catch {}
try { Get-PnpDevice -PresentOnly -Class USB | Where-Object { $_.Status -eq 'OK' } | ForEach-Object { WriteL 'usb' $_.FriendlyName 'OK' } } catch {}
try { Get-CimInstance Win32_DesktopMonitor -ErrorAction SilentlyContinue | ForEach-Object { WriteL 'monitor' ($_.Name + ' ' + $_.ScreenWidth + 'x' + $_.ScreenHeight) 'OK' } } catch {}
try { Get-CimInstance Win32_Battery | ForEach-Object { WriteL 'battery' $_.Name 'OK' } } catch {}
$sw.Close()
"#;

    run_powershell_lines(script)
}

/// 执行一段 PowerShell，每行输出作为 UTF-8 字符串返回（去除空行）。
/// 供本模块以及 `device` 模块做真实系统枚举复用。
pub(crate) fn run_powershell_lines(script: &str) -> Result<Vec<String>, String> {
    let path = run_powershell_to_file(script)?;
    let content = std::fs::read_to_string(&path).map_err(|e| format!("读取输出失败: {e}"))?;
    let _ = std::fs::remove_file(&path);
    Ok(content
        .lines()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect())
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    _sandbox: &HardwareSandbox,
    method: &str,
    _params: &Value,
) -> Result<Value, String> {
    match method {
        "summary" => {
            let sandbox = HardwareSandbox::new();
            let items = sandbox.summary()?;
            let count = items.len() as f64;
            Ok(Value::Obj(vec![
                ("items".into(), Value::Arr(items)),
                ("count".into(), Value::Num(count)),
            ]))
        }
        _ => Err(format!("未知硬件操作: {method}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn summary_returns_structured_snapshot() {
        // 本轮不依赖真实硬件：只验证结构完好（空 JSON 也能正常转为空列表）。
        let sb = HardwareSandbox::new();
        let items = sb.summary().unwrap();
        for item in items {
            match item {
                Value::Obj(fields) => {
                    assert!(fields.iter().any(|(k, _)| k == "category"));
                    assert!(fields.iter().any(|(k, _)| k == "name"));
                }
                _ => panic!("每个硬件条目应为对象"),
            }
        }
    }
}