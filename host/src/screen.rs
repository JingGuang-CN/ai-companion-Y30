use std::path::PathBuf;

use crate::json::Value;

#[derive(Debug, Clone)]
pub struct ScreenInfo {
    pub width: u32,
    pub height: u32,
    pub dpi_x: u32,
    pub dpi_y: u32,
}

#[derive(Debug, Clone)]
pub struct CaptureResult {
    pub path: PathBuf,
    pub width: u32,
    pub height: u32,
    pub format: String,
    pub size_bytes: u64,
}

#[derive(Debug, Clone, Default)]
pub struct ScreenSandbox {
    output_root: Option<PathBuf>,
    allow_fullscreen: bool,
    allow_region: bool,
    default_format: String,
}

impl ScreenSandbox {
    pub fn new() -> Self {
        Self {
            default_format: "png".to_string(),
            ..Default::default()
        }
    }

    pub fn with_output_root(mut self, root: impl AsRef<std::path::Path>) -> Self {
        self.output_root = Some(root.as_ref().to_path_buf());
        self
    }

    pub fn allow_fullscreen(mut self, allow: bool) -> Self {
        self.allow_fullscreen = allow;
        self
    }

    pub fn allow_region(mut self, allow: bool) -> Self {
        self.allow_region = allow;
        self
    }

    pub fn with_format(mut self, format: &str) -> Self {
        self.default_format = format.to_string();
        self
    }

    fn validate_output(&self, path: &str) -> Result<PathBuf, String> {
        let candidate = PathBuf::from(path);
        if let Some(ref root) = self.output_root {
            if !candidate.starts_with(root) {
                return Err(format!("输出路径不在允许范围: {path}"));
            }
        }
        Ok(candidate)
    }

    pub fn capture(
        &self,
        region: Option<(i32, i32, u32, u32)>,
        format: &str,
        output_path: &str,
    ) -> Result<CaptureResult, String> {
        let out_path = self.validate_output(output_path)?;

        if let Some(parent) = out_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| format!("创建目录失败: {e}"))?;
        }

        #[cfg(windows)]
        {
            capture_windows(region, &out_path, format)
        }
        #[cfg(not(windows))]
        {
            Err("截屏功能仅在 Windows 平台支持".to_string())
        }
    }

    pub fn get_info(&self) -> Result<ScreenInfo, String> {
        #[cfg(windows)]
        {
            Ok(ScreenInfo {
                width: unsafe { winapi::um::winuser::GetSystemMetrics(0) as u32 },
                height: unsafe { winapi::um::winuser::GetSystemMetrics(1) as u32 },
                dpi_x: unsafe { winapi::um::winuser::GetDpiForSystem() as u32 },
                dpi_y: unsafe { winapi::um::winuser::GetDpiForSystem() as u32 },
            })
        }
        #[cfg(not(windows))]
        {
            Err("屏幕信息仅在 Windows 平台支持".to_string())
        }
    }
}

#[cfg(windows)]
fn capture_windows(
    region: Option<(i32, i32, u32, u32)>,
    out_path: &std::path::Path,
    format: &str,
) -> Result<CaptureResult, String> {
    let format_upper = format.to_uppercase();

    let (width, height) = if let Some((_, _, width, height)) = region {
        (width, height)
    } else {
        let width = unsafe { winapi::um::winuser::GetSystemMetrics(0) } as u32;
        let height = unsafe { winapi::um::winuser::GetSystemMetrics(1) } as u32;
        (width, height)
    };

    let (x, y) = if let Some((region_x, region_y, _, _)) = region {
        (region_x, region_y)
    } else {
        (0, 0)
    };

    let script = if region.is_some() {
        format!(
            "$bmp = New-Object System.Drawing.Bitmap {width},{height};\
             $g = [System.Drawing.Graphics]::FromImage($bmp);\
             $g.CopyFromScreen({sx},{sy},0,0,$bmp.Size);\
             $bmp.Save('{path}', [System.Drawing.Imaging.ImageFormat]::{fmt});",
            sx = x,
            sy = y,
            path = out_path.to_string_lossy().replace('\\', "\\\\"),
            fmt = if format_upper == "BMP" { "Bmp" } else { "Png" }
        )
    } else {
        format!(
            "$bmp = New-Object System.Drawing.Bitmap {width},{height};\
             $g = [System.Drawing.Graphics]::FromImage($bmp);\
             $g.CopyFromScreen(0,0,0,0,$bmp.Size);\
             $bmp.Save('{path}', [System.Drawing.Imaging.ImageFormat]::{fmt});",
            path = out_path.to_string_lossy().replace('\\', "\\\\"),
            fmt = if format_upper == "BMP" { "Bmp" } else { "Png" }
        )
    };

    let success = std::process::Command::new("powershell")
        .arg("-Command")
        .arg(&script)
        .status()
        .map(|status| status.success())
        .unwrap_or(false);

    if !success {
        return Err("截屏失败（PowerShell）".to_string());
    }

    let size = std::fs::metadata(out_path)
        .map(|metadata| metadata.len())
        .unwrap_or(0);
    Ok(CaptureResult {
        path: out_path.to_path_buf(),
        width,
        height,
        format: format.to_string(),
        size_bytes: size,
    })
}

pub fn invoke(sandbox: &ScreenSandbox, method: &str, params: &Value) -> Result<Value, String> {
    match method {
        "capture" => {
            let region: Option<(i32, i32, u32, u32)> = if sandbox.allow_region {
                params.get("region").and_then(|v| {
                    if let Value::Arr(items) = v {
                        if items.len() >= 4 {
                            let x = items[0].as_u64()? as i32;
                            let y = items[1].as_u64()? as i32;
                            let width = items[2].as_u64()? as u32;
                            let height = items[3].as_u64()? as u32;
                            Some((x, y, width, height))
                        } else {
                            None
                        }
                    } else {
                        None
                    }
                })
            } else {
                None
            };
            let format = params
                .get("format")
                .and_then(|v| v.as_str())
                .unwrap_or(&sandbox.default_format);
            let output = params
                .get("output")
                .and_then(|v| v.as_str())
                .ok_or("缺少 output 字段")?;
            let result = sandbox.capture(region, format, output)?;
            Ok(Value::Obj(vec![
                (
                    "path".into(),
                    Value::Str(result.path.to_string_lossy().to_string()),
                ),
                ("width".into(), Value::Num(result.width as f64)),
                ("height".into(), Value::Num(result.height as f64)),
                ("format".into(), Value::Str(result.format)),
                ("size_bytes".into(), Value::Num(result.size_bytes as f64)),
            ]))
        }
        "info" => {
            let info = sandbox.get_info()?;
            Ok(Value::Obj(vec![
                ("width".into(), Value::Num(info.width as f64)),
                ("height".into(), Value::Num(info.height as f64)),
                ("dpi_x".into(), Value::Num(info.dpi_x as f64)),
                ("dpi_y".into(), Value::Num(info.dpi_y as f64)),
            ]))
        }
        _ => Err(format!("未知屏幕操作: {method}")),
    }
}

#[cfg(test)]
#[cfg(windows)]
mod tests {
    use super::*;

    #[test]
    fn capture_info() {
        let sandbox = ScreenSandbox::new();
        let info = sandbox.get_info().unwrap();
        assert!(info.width > 0);
        assert!(info.height > 0);
    }
}
