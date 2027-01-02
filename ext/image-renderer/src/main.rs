use image::GenericImageView;
use serde_json::{json, Value};
use std::io::{BufRead, Write};
use std::path::{Path, PathBuf};

fn main() {
    let (port, data_dir) = parse_args(std::env::args().skip(1).collect());
    let _ = std::fs::create_dir_all(&data_dir);
    eprintln!(
        "yoruprism-image-renderer: stdio NDJSON-RPC ready (port={}, data-dir={})",
        port,
        data_dir.display()
    );

    let stdin = std::io::stdin();
    let mut stdout = std::io::stdout();
    for line in stdin.lock().lines() {
        let line = match line {
            Ok(line) => line,
            Err(_) => break,
        };
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let response = match serde_json::from_str::<Value>(trimmed) {
            Ok(message) => dispatch(&message, &data_dir),
            Err(e) => error_reply(Value::Null, -32700, &format!("请求不是合法 JSON: {e}")),
        };
        if let Ok(mut encoded) = serde_json::to_string(&response) {
            encoded.push('\n');
            let _ = stdout.write_all(encoded.as_bytes());
            let _ = stdout.flush();
        }
    }
}

fn parse_args(args: Vec<String>) -> (u16, PathBuf) {
    let mut port = 8081u16;
    let mut data_dir = std::env::temp_dir().join("yoruprism-images");
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--port" => {
                if let Some(port_value) = args.get(i + 1).and_then(|text| text.parse().ok()) {
                    port = port_value;
                    i += 1;
                }
            }
            "--data-dir" => {
                if let Some(dir_value) = args.get(i + 1) {
                    data_dir = PathBuf::from(dir_value);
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
    let method = msg
        .get("method")
        .and_then(|value| value.as_str())
        .unwrap_or_default();
    let params = msg.get("params").cloned().unwrap_or(Value::Null);
    match method {
        "image.render" => image_render(&id, &params, data_dir),
        "image.convert" => image_convert(&id, &params, data_dir),
        "image.thumbnail" => image_thumbnail(&id, &params, data_dir),
        "" => error_reply(id, -32600, "请求缺少 method"),
        _ => error_reply(
            id,
            -32601,
            &format!(
                "未知方法: {method}（本示例仅提供 image.render / image.convert / image.thumbnail）"
            ),
        ),
    }
}

fn error_reply(id: Value, code: i64, message: &str) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": message}})
}

fn ok_reply(id: Value, result: Value) -> Value {
    json!({"jsonrpc": "2.0", "id": id, "result": result})
}

fn image_render(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let width = params
        .get("width")
        .and_then(|v| v.as_u64())
        .unwrap_or(640)
        .clamp(8, 4096) as u32;
    let height = params
        .get("height")
        .and_then(|v| v.as_u64())
        .unwrap_or(480)
        .clamp(8, 4096) as u32;
    let text = params
        .get("text")
        .and_then(|v| v.as_str())
        .unwrap_or("yoruprism-image-renderer");
    let format = params
        .get("format")
        .and_then(|v| v.as_str())
        .unwrap_or("png");

    if format == "svg" {
        let svg = format!(
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}"><rect width="100%" height="100%" fill="#1e3a8a"/><text x="50%" y="50%" fill="#ffffff" font-size="32" text-anchor="middle" dominant-baseline="middle">{text}</text></svg>"##,
        );
        let name = format!(
            "render_{}.svg",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|duration| duration.as_millis())
                .unwrap_or(0)
        );
        let path = data_dir.join(name);
        return match std::fs::write(&path, &svg) {
            Ok(_) => ok_reply(id.clone(), file_dto(&path, "svg", width, height)),
            Err(e) => error_reply(id.clone(), -32001, &format!("SVG 落盘失败: {e}")),
        };
    }

    let img = image::RgbImage::from_fn(width, height, |x, y| {
        let blend = (x + y) as f32 / (width + height - 2) as f32;
        let red = (0x8f as f32 * (1.0 - blend) + 0xf9 as f32 * blend) as u8;
        let green = (0x2d as f32 * (1.0 - blend) + 0x71 as f32 * blend) as u8;
        let blue = (0xd6 as f32 * (1.0 - blend) + 0x31 as f32 * blend) as u8;
        if (x / 64 + y / 64) % 2 == 0 {
            image::Rgb([red, green, blue])
        } else {
            image::Rgb([red.wrapping_sub(24), green, blue])
        }
    });
    let name = format!(
        "render_{}.png",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0)
    );
    let path = data_dir.join(name);
    match img.save(&path) {
        Ok(_) => ok_reply(id.clone(), file_dto(&path, "png", width, height)),
        Err(e) => error_reply(id.clone(), -32001, &format!("PNG 渲染失败: {e}")),
    }
}

fn image_convert(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let source_path = match params.get("src").and_then(|v| v.as_str()) {
        Some(path) => PathBuf::from(path),
        None => return error_reply(id.clone(), -32602, "image.convert 需 src 文件路径"),
    };
    let target_format = params.get("to").and_then(|v| v.as_str()).unwrap_or("png");
    let img = match image::open(&source_path) {
        Ok(image) => image,
        Err(e) => {
            return error_reply(
                id.clone(),
                -32002,
                &format!("读取源图失败 {source_path:?}: {e}"),
            )
        }
    };
    let (width, height) = img.dimensions();
    let stem = format!(
        "convert_{}.{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0),
        target_format
    );
    let path = data_dir.join(stem);
    let save_result = match target_format {
        "jpeg" | "jpg" => img.to_rgb8().save(&path),
        "png" => img.save(&path),
        _ => {
            return error_reply(
                id.clone(),
                -32602,
                &format!("不支持的输出格式: {target_format}（支持 png/jpeg）"),
            )
        }
    };
    match save_result {
        Ok(_) => ok_reply(id.clone(), file_dto(&path, target_format, width, height)),
        Err(e) => error_reply(id.clone(), -32001, &format!("转换落盘失败: {e}")),
    }
}

fn image_thumbnail(id: &Value, params: &Value, data_dir: &Path) -> Value {
    let source_path = match params.get("src").and_then(|v| v.as_str()) {
        Some(path) => PathBuf::from(path),
        None => return error_reply(id.clone(), -32602, "image.thumbnail 需 src 文件路径"),
    };
    let target_width = params
        .get("width")
        .and_then(|v| v.as_u64())
        .unwrap_or(160)
        .clamp(8, 4096) as u32;
    let img = match image::open(&source_path) {
        Ok(image) => image,
        Err(e) => {
            return error_reply(
                id.clone(),
                -32002,
                &format!("读取源图失败 {source_path:?}: {e}"),
            )
        }
    };
    let (original_width, original_height) = img.dimensions();
    let ratio = target_width as f32 / original_width as f32;
    let target_height = (original_height as f32 * ratio).round().max(8.0) as u32;
    let thumb = img.thumbnail(target_width, target_height);
    let stem = format!(
        "thumb_{}.png",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0)
    );
    let path = data_dir.join(stem);
    match thumb.save(&path) {
        Ok(_) => ok_reply(
            id.clone(),
            file_dto(&path, "png", target_width, target_height),
        ),
        Err(e) => error_reply(id.clone(), -32001, &format!("缩略图落盘失败: {e}")),
    }
}

fn file_dto(path: &Path, format: &str, width: u32, height: u32) -> Value {
    let bytes = std::fs::metadata(path)
        .map(|metadata| metadata.len())
        .unwrap_or(0);
    json!({
        "ok": true,
        "path": path.to_string_lossy(),
        "format": format,
        "width": width,
        "height": height,
        "bytes": bytes,
    })
}
