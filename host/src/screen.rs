//! 屏幕服务：截屏、获取屏幕分辨率。
//!
//! 插件通过 `core.host.screen.capture` 调用。
//! 使用 Windows GDI 或 CrossWindow 方案；此处以跨平台抽象接口实现。

use std::path::PathBuf;

use crate::json::Value;

/// 屏幕分辨率信息。
#[derive(Debug, Clone)]
pub struct ScreenInfo {
    pub width: u32,
    pub height: u32,
    pub dpi_x: u32,
    pub dpi_y: u32,
}

/// 截屏结果（原始像素数据或文件路径）。
#[derive(Debug, Clone)]
pub struct CaptureResult {
    pub path: PathBuf,
    pub width: u32,
    pub height: u32,
    pub format: String,
    pub size_bytes: u64,
}

/// 屏幕服务沙箱（限制截屏区域和输出路径）。
#[derive(Debug, Clone, Default)]
pub struct ScreenSandbox {
    /// 允许保存的路径前缀（空 = 任意）。
    output_root: Option<PathBuf>,
    /// 是否允许全屏截屏。
    allow_fullscreen: bool,
    /// 是否允许指定区域截屏。
    allow_region: bool,
    /// 默认截图格式（png / jpg / bmp）。
    default_format: String,
}

impl ScreenSandbox {
    pub fn new() -> Self {
        Self {
            default_format: "png".to_string(),
            ..Default::default()
        }
    }

    /// 限制输出路径。
    pub fn with_output_root(mut self, root: impl AsRef<std::path::Path>) -> Self {
        self.output_root = Some(root.as_ref().to_path_buf());
        self
    }

    /// 允许全屏截屏。
    pub fn allow_fullscreen(mut self, allow: bool) -> Self {
        self.allow_fullscreen = allow;
        self
    }

    /// 允许指定区域截屏。
    pub fn allow_region(mut self, allow: bool) -> Self {
        self.allow_region = allow;
        self
    }

    /// 设置默认格式。
    pub fn with_format(mut self, fmt: &str) -> Self {
        self.default_format = fmt.to_string();
        self
    }

    /// 验证输出路径。
    fn validate_output(&self, path: &str) -> Result<PathBuf, String> {
        let p = PathBuf::from(path);
        if let Some(ref root) = self.output_root {
            if !p.starts_with(root) {
                return Err(format!("输出路径不在允许范围: {path}"));
            }
        }
        Ok(p)
    }

    /// 截屏（全屏或指定区域）。
    ///
    /// 跨平台实现策略：
    /// - Windows: 使用 `gdi32::BitBlt` 或 `dxgi` 捕获
    /// - macOS: 使用 `CoreGraphics` 截屏
    /// - Linux: 使用 `xdotool` / `scrot` / `import`（ImageMagick）
    ///
    /// 当前以跨平台抽象接口提供，实际实现需按 OS 分发。
    /// 首次实现仅支持 Windows。
    pub fn capture(
        &self,
        region: Option<(i32, i32, u32, u32)>,
        format: &str,
        output_path: &str,
    ) -> Result<CaptureResult, String> {
        let out_path = self.validate_output(output_path)?;

        // 确保父目录存在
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

    /// 获取屏幕信息。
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

    // 获取屏幕分辨率
    let (width, height) = if let Some((_, _, w, h)) = region {
        (w, h)
    } else {
        let w = unsafe { winapi::um::winuser::GetSystemMetrics(0) } as u32;
        let h = unsafe { winapi::um::winuser::GetSystemMetrics(1) } as u32;
        (w, h)
    };

    // 使用 PowerShell 截图（System.Windows.Forms + System.Drawing）
    let (x, y) = if let Some((rx, ry, _, _)) = region {
        (rx, ry)
    } else {
        (0, 0)
    };

    let script = if region.is_some() {
        format!(
            "$bmp = New-Object System.Drawing.Bitmap {w},{h};\
             $g = [System.Drawing.Graphics]::FromImage($bmp);\
             $g.CopyFromScreen({sx},{sy},0,0,$bmp.Size);\
             $bmp.Save('{path}', [System.Drawing.Imaging.ImageFormat]::{fmt});",
            w = width,
            h = height,
            sx = x,
            sy = y,
            path = out_path.to_string_lossy().replace('\\', "\\\\"),
            fmt = if format_upper == "BMP" { "Bmp" } else { "Png" }
        )
    } else {
        format!(
            "$bmp = New-Object System.Drawing.Bitmap {w},{h};\
             $g = [System.Drawing.Graphics]::FromImage($bmp);\
             $g.CopyFromScreen(0,0,0,0,$bmp.Size);\
             $bmp.Save('{path}', [System.Drawing.Imaging.ImageFormat]::{fmt});",
            w = width,
            h = height,
            path = out_path.to_string_lossy().replace('\\', "\\\\"),
            fmt = if format_upper == "BMP" { "Bmp" } else { "Png" }
        )
    };

    let success = std::process::Command::new("powershell")
        .arg("-Command")
        .arg(&script)
        .status()
        .map(|s| s.success())
        .unwrap_or(false);

    if !success {
        return Err("截屏失败（PowerShell）".to_string());
    }

    let size = std::fs::metadata(out_path).map(|m| m.len()).unwrap_or(0);
    Ok(CaptureResult {
        path: out_path.to_path_buf(),
        width,
        height,
        format: format.to_string(),
        size_bytes: size,
    })
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    sandbox: &ScreenSandbox,
    method: &str,
    params: &Value,
) -> Result<Value, String> {
    match method {
        "capture" => {
            let region: Option<(i32, i32, u32, u32)> = if sandbox.allow_region {
                params.get("region").and_then(|v| {
                    if let Value::Arr(items) = v {
                        if items.len() >= 4 {
                            let x = items[0].as_u64()? as i32;
                            let y = items[1].as_u64()? as i32;
                            let w = items[2].as_u64()? as u32;
                            let h = items[3].as_u64()? as u32;
                            Some((x, y, w, h))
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
                ("path".into(), Value::Str(result.path.to_string_lossy().to_string())),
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
        let sb = ScreenSandbox::new();
        let info = sb.get_info().unwrap();
        assert!(info.width > 0);
        assert!(info.height > 0);
    }
}
