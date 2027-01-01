//! Y30 图片渲染引擎——示例 sidecar 二进制。
//!
//! 作为插件的配套可执行程序，它只做三件事：
//! 1. 从 stdin 按行读取 NDJSON-RPC 请求（与 host 的侧车协议一致：{jsonrpc,method,params,id}）；
//! 2. 真正地执行请求（不是壳）：渲染/转换/缩略图全部落盘为真实图片文件；
//! 3. 按 request_id 写回 {jsonrpc,id,result}（失败则写 {jsonrpc,id,error}）。
//!
//! 说明：stdout 只输出协议行（host 按行解析）；任何调试信息一律走 stderr。

use std::io::{BufRead, Write};
use std::path::{Path, PathBuf};
use serde_json::{json, Value};
use image::GenericImageView;

fn main() {
    let (port, data_dir) = parse_args(std::env::args().skip(1).collect());
    let _ = std::fs::create_dir_all(&data_dir);
    eprintln!("y30-image-renderer: stdio NDJSON-RPC ready (port={}, data-dir={})", port, data_dir.display());

    let stdin = std::io::stdin();
    let mut out = std::io::stdout();
    for line in stdin.lock().lines() {
        let line = match line {
            Ok(l) => l,
            Err(_) => break,
        };
        let raw = line.trim();
        if raw.is_empty() {
            continue;
        }
        let resp = match serde_json::from_str::<Value>(raw) {
            Ok(msg) => dispatch(&msg, &data_dir),
            Err(e) => error_reply(Value::Null, -32700, &format!("请求不是合法 JSON: {e}")),
        };
        if let Ok(mut s) = serde_json::to_string(&resp) {
            s.push('\n');
            let _ = out.write_all(s.as_bytes());
            let _ = out.flush();
        }
    }
}

/// 手写参数解析：--port 8081 --data-dir <dir>（未知参数忽略）。
fn parse_args(args: Vec<String>) -> (u16, PathBuf) {
    let mut port = 8081u16;
    let mut data_dir = std::env::temp_dir().join("y30-images");
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => {
                if let Some(v) = args.get(i + 1).and_then(|s| s.parse().ok()) {
                    port = v;
                    i += 1;
                }
            }
            "--data-dir" => {
                if let Some(v) = args.get(i + 1) {
                    data_dir = PathBuf::from(v);
                    i += 1;
                }
            }
            _ => {}
        }
        i += 1;
    }
    (port, data_dir)
}

fn dispatch(msg: &Value, data_dir: &Path) -> Value {
    let id = msg.get("id").cloned().unwrap_or(Value::Null);
    let method = msg.get("method").and_then(|m| m.as_str()).unwrap_or_default();
    let params = msg.get("params").cloned().unwrap_or(Value::Null);
    match method {
        "image.render" => image_render(&id, &params, data_dir),
        "image.convert" => image_convert(&id, &params, data_dir),
        "image.thumbnail" => image_thumbnail(&id, &params, data_dir),
        "" => error_reply(id, -32600, "请求缺少 method"),
        _ => error_reply(id, -32601, &format!("未知方法: {method}（本示例仅提供 image.render / image.convert / image.thumbnail）")),
    }
}

fn error_reply(id: Value, code: i64, message: &str) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}})
}

fn ok_reply(id: Value, result: Value) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "result": result})
}

/// 真实渲染一张 PNG（渐变底 + 纯色区块），写入 data-dir 并返回路径/尺寸/字节数。
/// 参数：{text?, width?, height?, format?("png")}
fn image_render(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let width = params.get("width").and_then(|v| v.as_u64()).unwrap_or(640).clamp(8, 4096) as u32;
    let height = params.get("height").and_then(|v| v.as_u64()).unwrap_or(480).clamp(8, 4096) as u32;
    let text = params.get("text").and_then(|v| v.as_str()).unwrap_or("y30-image-renderer");
    let fmt = params.get("format").and_then(|v| v.as_str()).unwrap_or("png");

    if fmt == "svg" {
        // SVG 是纯文本，真实生成并落盘
        let svg = format!(
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}"><rect width="100%" height="100%" fill="#1e3a8a"/><text x="50%" y="50%" fill="#ffffff" font-size="32" text-anchor="middle" dominant-baseline="middle">{text}</text></svg>"##,
        );
        let name = format!("render_{}.svg", std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0));
        let path = data_dir.join(name);
        return match std::fs::write(&path, &svg) {
            Ok(_) => ok_reply(id.clone(), file_dto(&path, "svg", width, height)),
            Err(e) => error_reply(id.clone(), -32001, &format!("SVG 落盘失败: {e}")),
        };
    }

    let img = image::RgbImage::from_fn(width, height, |x, y| {
        // 对角线渐变：左上蓝 → 右下橙，中间撒一块对比色，看着不像白板
        let t = (x + y) as f32 / (width + height - 2) as f32;
        let r = (0x8f as f32 * (1.0 - t) + 0xf9 as f32 * t) as u8;
        let g = (0x2d as f32 * (1.0 - t) + 0x71 as f32 * t) as u8;
        let b = (0xd6 as f32 * (1.0 - t) + 0x31 as f32 * t) as u8;
        if (x / 64 + y / 64) % 2 == 0 { image::Rgb([r, g, b]) } else { image::Rgb([r.wrapping_sub(24), g, b]) }
    });
    let name = format!("render_{}.png", std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0));
    let path = data_dir.join(name);
    match img.save(&path) {
        Ok(_) => ok_reply(id.clone(), file_dto(&path, "png", width, height)),
        Err(e) => error_reply(id.clone(), -32001, &format!("PNG 渲染失败: {e}")),
    }
}

/// 转换图片格式：{src, from?, to: "png"|"jpeg"}（src 为文件路径，支持 png/jpeg）。
fn image_convert(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let src = match params.get("src").and_then(|v| v.as_str()) {
        Some(s) => PathBuf::from(s),
        None => return error_reply(id.clone(), -32602, "image.convert 需 src 文件路径"),
    };
    let to = params.get("to").and_then(|v| v.as_str()).unwrap_or("png");
    let img = match image::open(&src) {
        Ok(i) => i,
        Err(e) => return error_reply(id.clone(), -32002, &format!("读取源图失败 {src:?}: {e}")),
    };
    let (w, h) = img.dimensions();
    let stem = format!(
        "convert_{}.{}",
        std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0),
        to
    );
    let path = data_dir.join(stem);
    let r = match to {
        "jpeg" | "jpg" => img.to_rgb8().save(&path),
        "png" => img.save(&path),
        _ => return error_reply(id.clone(), -32602, &format!("不支持的输出格式: {to}（支持 png/jpeg）")),
    };
    match r {
        Ok(_) => ok_reply(id.clone(), file_dto(&path, to, w, h)),
        Err(e) => error_reply(id.clone(), -32001, &format!("转换落盘失败: {e}")),
    }
}

/// 生成缩略图：{src, width?, height?} → 等比缩放后落盘（png）。
fn image_thumbnail(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let src = match params.get("src").and_then(|v| v.as_str()) {
        Some(s) => PathBuf::from(s),
        None => return error_reply(id.clone(), -32602, "image.thumbnail 需 src 文件路径"),
    };
    let target_w = params.get("width").and_then(|v| v.as_u64()).unwrap_or(160).clamp(8, 4096) as u32;
    let img = match image::open(&src) {
        Ok(i) => i,
        Err(e) => return error_reply(id.clone(), -32002, &format!("读取源图失败 {src:?}: {e}")),
    };
    let orig = img.dimensions();
    let ratio = target_w as f32 / orig.0 as f32;
    let target_h = (orig.1 as f32 * ratio).round().max(8.0) as u32;
    let thumb = img.thumbnail(target_w, target_h);
    let stem = format!(
        "thumb_{}.png",
        std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis()).unwrap_or(0)
    );
    let path = data_dir.join(stem);
    match thumb.save(&path) {
        Ok(_) => ok_reply(id.clone(), file_dto(&path, "png", target_w, target_h)),
        Err(e) => error_reply(id.clone(), -32001, &format!("缩略图落盘失败: {e}")),
    }
}

/// 落盘结果统一描述：{path, format, width, height, bytes}
fn file_dto(path: &Path, format: &str, width: u32, height: u32) -> Value {
    let bytes = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    json!({
        "ok": true,
        "path": path.to_string_lossy(),
        "format": format,
        "width": width,
        "height": height,
        "bytes": bytes,
    })
}