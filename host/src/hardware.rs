use crate::json::Value;

#[derive(Debug, Clone, Default)]
pub struct HardwareSandbox {}

impl HardwareSandbox {
    pub fn new() -> Self {
        Self::default()
    }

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

fn run_powershell_to_file(script: &str) -> Result<std::path::PathBuf, String> {
    let mut path = std::env::temp_dir();
    let file_name = format!(
        "yoruprism_hw_{}_{}.txt",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.subsec_nanos())
            .unwrap_or(0)
    );
    path.push(file_name);

    let escaped = path.to_string_lossy().replace('\\', "/");
    let script = script.replace("{{YORUPRISM_HW_PATH}}", &escaped);

    let status = std::process::Command::new("powershell")
        .arg("-NoProfile")
        .arg("-NonInteractive")
        .arg("-Command")
        .arg(&script)
        .status()
        .map(|status| status.success())
        .unwrap_or(false);

    if !status {
        return Err("硬件枚举失败（PowerShell）".to_string());
    }
    Ok(path)
}

fn enumerate_hardware_lines() -> Result<Vec<String>, String> {
    let script = r#"
$sw = [System.IO.StreamWriter]::new('{{YORUPRISM_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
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

pub(crate) fn run_powershell_lines(script: &str) -> Result<Vec<String>, String> {
    let path = run_powershell_to_file(script)?;
    let content = std::fs::read_to_string(&path).map_err(|e| format!("读取输出失败: {e}"))?;
    let _ = std::fs::remove_file(&path);
    Ok(content
        .lines()
        .map(|line| line.trim().to_string())
        .filter(|line| !line.is_empty())
        .collect())
}

pub fn invoke(_sandbox: &HardwareSandbox, method: &str, _params: &Value) -> Result<Value, String> {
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
        let sandbox = HardwareSandbox::new();
        let items = sandbox.summary().unwrap();
        for item in items {
            match item {
                Value::Obj(fields) => {
                    assert!(fields.iter().any(|(key, _)| key == "category"));
                    assert!(fields.iter().any(|(key, _)| key == "name"));
                }
                _ => panic!("每个硬件条目应为对象"),
            }
        }
    }
}
