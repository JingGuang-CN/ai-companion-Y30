use std::collections::HashMap;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use crate::json::Value;

#[derive(Debug, Clone, Default)]
pub struct Sandbox {
    allow_roots: Vec<PathBuf>,
    deny_prefixes: Vec<PathBuf>,
    cwd: Option<PathBuf>,
}

impl Sandbox {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_allow_root(mut self, root: impl AsRef<Path>) -> Self {
        self.allow_roots.push(root.as_ref().to_path_buf());
        self
    }

    pub fn with_deny_prefix(mut self, prefix: impl AsRef<Path>) -> Self {
        self.deny_prefixes.push(prefix.as_ref().to_path_buf());
        self
    }

    pub fn with_cwd(mut self, cwd: impl AsRef<Path>) -> Self {
        self.cwd = Some(cwd.as_ref().to_path_buf());
        self
    }

    pub fn resolve(&self, raw: &str) -> Result<PathBuf, String> {
        let resolved = if raw.starts_with('/') || raw.starts_with('\\') {
            PathBuf::from(raw)
        } else if let Some(ref cwd) = self.cwd {
            cwd.join(raw)
        } else {
            PathBuf::from(raw)
        };

        let norm = sanitize_path(&resolved).ok_or_else(|| format!("路径穿越无效: {raw}"))?;

        for prefix in &self.deny_prefixes {
            if norm.starts_with(prefix) {
                return Err(format!("路径被禁止访问: {norm:?}"));
            }
        }

        if !self.allow_roots.is_empty() {
            let is_allowed = self.allow_roots.iter().any(|r| norm.starts_with(r));
            if !is_allowed {
                return Err(format!("路径不在沙箱允许范围: {norm:?}"));
            }
        }

        Ok(norm)
    }
}

fn sanitize_path(p: &Path) -> Option<PathBuf> {
    let s = p.to_string_lossy().into_owned();

    let prefix_len =
        if s.len() >= 2 && s.as_bytes()[0].is_ascii_alphabetic() && s.as_bytes()[1] == b':' {
            2
        } else {
            0
        };
    let rest = &s[prefix_len..];

    let normalized = rest.replace('\\', "/");
    let normalized = normalized.strip_prefix('/').unwrap_or(&normalized);

    let parts: Vec<&str> = normalized.split('/').collect();
    let mut stack: Vec<&str> = Vec::new();
    for part in parts {
        match part {
            "" | "." => {}
            ".." => {
                if stack.is_empty() || (prefix_len > 0 && stack.len() == 1) {
                    return None;
                }
                stack.pop();
            }
            _ => stack.push(part),
        }
    }

    let joined = if prefix_len > 0 {
        format!("{}\\{}", &s[..prefix_len], stack.join("\\"))
    } else {
        stack.join("\\")
    };
    if joined.is_empty() {
        return None;
    }
    Some(PathBuf::from(joined))
}

pub fn read_text(sandbox: &Sandbox, path: &str) -> Result<String, String> {
    let resolved = sandbox.resolve(path)?;
    std::fs::read_to_string(&resolved).map_err(|e| format!("读取文件失败 [{path}]: {e}"))
}

pub fn read_bytes(sandbox: &Sandbox, path: &str) -> Result<Vec<u8>, String> {
    let resolved = sandbox.resolve(path)?;
    std::fs::read(&resolved).map_err(|e| format!("读取文件失败 [{path}]: {e}"))
}

pub fn list_dir(sandbox: &Sandbox, path: &str) -> Result<Vec<String>, String> {
    let resolved = sandbox.resolve(path)?;
    if !resolved.is_dir() {
        return Err(format!("路径不是目录: {path}"));
    }
    let mut entries = Vec::new();
    for entry in std::fs::read_dir(&resolved).map_err(|e| format!("读取目录失败 [{path}]: {e}"))?
    {
        let entry = entry.map_err(|e| format!("读取目录条目失败: {e}"))?;
        let name = entry.file_name().to_string_lossy().to_string();
        entries.push(name);
    }
    entries.sort();
    Ok(entries)
}

pub fn metadata(sandbox: &Sandbox, path: &str) -> Result<Value, String> {
    let resolved = sandbox.resolve(path)?;
    let meta = std::fs::metadata(&resolved).map_err(|e| format!("获取元数据失败 [{path}]: {e}"))?;
    let modified = meta
        .modified()
        .ok()
        .map(|t| {
            t.duration_since(UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0)
        })
        .unwrap_or(0);
    Ok(Value::Obj(vec![
        ("path".into(), Value::Str(path.to_string())),
        ("size".into(), Value::Num(meta.len() as f64)),
        ("is_dir".into(), Value::Bool(meta.is_dir())),
        ("modified_at".into(), Value::Num(modified as f64)),
    ]))
}

pub fn write_text(sandbox: &Sandbox, path: &str, content: &str) -> Result<String, String> {
    let resolved = sandbox.resolve(path)?;
    ensure_parent_dir(&resolved)?;
    std::fs::write(&resolved, content).map_err(|e| format!("写入文件失败 [{path}]: {e}"))?;
    Ok(format!("wrote {} bytes to {}", content.len(), path))
}

pub fn write_bytes(sandbox: &Sandbox, path: &str, data: &[u8]) -> Result<String, String> {
    let resolved = sandbox.resolve(path)?;
    ensure_parent_dir(&resolved)?;
    std::fs::write(&resolved, data).map_err(|e| format!("写入文件失败 [{path}]: {e}"))?;
    Ok(format!("wrote {} bytes to {}", data.len(), path))
}

fn ensure_parent_dir(path: &Path) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("创建目录失败 [{:?}]: {e}", parent))?;
    }
    Ok(())
}

pub fn delete(sandbox: &Sandbox, path: &str) -> Result<String, String> {
    let resolved = sandbox.resolve(path)?;
    if resolved.is_dir() {
        std::fs::remove_dir(&resolved).map_err(|e| format!("删除目录失败（非空）[{path}]: {e}"))?;
    } else {
        std::fs::remove_file(&resolved).map_err(|e| format!("删除文件失败 [{path}]: {e}"))?;
    }
    Ok(format!("deleted: {path}"))
}

pub fn encrypt(sandbox: &Sandbox, src: &str, dest: &str, password: &str) -> Result<String, String> {
    if password.is_empty() {
        return Err("密码不能为空".to_string());
    }
    let src_resolved = sandbox.resolve(src)?;
    let dest_resolved = sandbox.resolve(dest)?;
    if !src_resolved.exists() {
        return Err(format!("源路径不存在: {src}"));
    }
    ensure_parent_dir(&dest_resolved)?;

    let file = std::fs::File::create(&dest_resolved)
        .map_err(|e| format!("创建加密 zip 失败 [{src}]: {e}"))?;
    let mut writer = zip::ZipWriter::new(file);
    let options: zip::write::FileOptions<()> = zip::write::FileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated)
        .with_aes_encryption(zip::AesMode::Aes256, password);

    if src_resolved.is_dir() {
        for entry in walk_dir(&src_resolved).map_err(|e| e.to_string())? {
            let rel = entry
                .strip_prefix(&src_resolved)
                .map_err(|_| "路径解析失败")?;
            let rel_str = rel.to_string_lossy();
            if entry.is_dir() {
                writer
                    .start_file(&format!("{rel_str}/"), options.clone())
                    .map_err(|e| format!("添加文件夹失败 [{rel_str}]: {e}"))?;
            } else {
                let mut f = std::fs::File::open(&entry)
                    .map_err(|e| format!("打开文件失败 [{entry:?}]: {e}"))?;
                let mut buf = Vec::new();
                f.read_to_end(&mut buf).map_err(|e| e.to_string())?;
                writer
                    .start_file(&rel_str, options.clone())
                    .map_err(|e| format!("添加文件失败 [{rel_str}]: {e}"))?;
                writer.write_all(&buf).map_err(|e| e.to_string())?;
            }
        }
    } else if src_resolved.is_file() {
        let name = src_resolved
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut f =
            std::fs::File::open(&src_resolved).map_err(|e| format!("打开文件失败 [{src}]: {e}"))?;
        let mut buf = Vec::new();
        f.read_to_end(&mut buf).map_err(|e| e.to_string())?;
        writer
            .start_file(&name, options)
            .map_err(|e| format!("添加文件失败 [{name}]: {e}"))?;
        writer.write_all(&buf).map_err(|e| e.to_string())?;
    } else {
        return Err(format!("路径不存在: {src}"));
    }

    writer
        .finish()
        .map_err(|e| format!("完成加密 zip 写入失败 [{src}]: {e}"))?;
    Ok(format!("已加密打包: {src} → {}", dest_resolved.display()))
}

pub fn decrypt(
    sandbox: &Sandbox,
    path: &str,
    dest: &str,
    password: &str,
) -> Result<String, String> {
    if password.is_empty() {
        return Err("密码不能为空".to_string());
    }
    let resolved = sandbox.resolve(path)?;
    let dest_resolved = sandbox.resolve(dest)?;
    if !resolved.exists() {
        return Err(format!("加密 zip 文件不存在: {path}"));
    }
    ensure_parent_dir(&dest_resolved)?;

    let file =
        std::fs::File::open(&resolved).map_err(|e| format!("打开加密 zip 失败 [{path}]: {e}"))?;
    let mut archive =
        zip::ZipArchive::new(file).map_err(|e| format!("解析 zip 文件失败 [{path}]: {e}"))?;

    let mut count = 0u64;
    for i in 0..archive.len() {
        let mut entry = archive
            .by_index_decrypt(i, password.as_bytes())
            .map_err(|_| format!("密码错误或 zip 损坏，无法读取条目 {i}"))?;
        let outpath = dest_resolved.join(entry.mangled_name());
        if entry.name().ends_with('/') {
            std::fs::create_dir_all(&outpath)
                .map_err(|e| format!("创建目录失败 [{outpath:?}]: {e}"))?;
        } else {
            ensure_parent_dir(&outpath)?;
            let mut f = std::fs::File::create(&outpath)
                .map_err(|e| format!("创建文件失败 [{outpath:?}]: {e}"))?;
            std::io::copy(&mut entry, &mut f)
                .map_err(|e| format!("写入文件失败 [{outpath:?}]: {e}"))?;
        }
        count += 1;
    }
    Ok(format!(
        "已解密解压 {} 项到: {}",
        count,
        dest_resolved.display()
    ))
}

pub fn compress_to_zip(sandbox: &Sandbox, src: &str, dest: &str) -> Result<String, String> {
    let src_resolved = sandbox.resolve(src)?;
    let dest_resolved = sandbox.resolve(dest)?;
    ensure_parent_dir(&dest_resolved)?;

    let file = std::fs::File::create(&dest_resolved)
        .map_err(|e| format!("创建 zip 文件失败 [{dest}]: {e}"))?;
    let mut writer = zip::ZipWriter::new(file);
    let options: zip::write::FileOptions<()> =
        zip::write::FileOptions::default().compression_method(zip::CompressionMethod::Deflated);

    if src_resolved.is_dir() {
        for entry in walk_dir(&src_resolved).map_err(|e| e.to_string())? {
            let rel = entry
                .strip_prefix(&src_resolved)
                .map_err(|_| "路径解析失败")?;
            let rel_str = rel.to_string_lossy();
            if entry.is_dir() {
                writer
                    .start_file(&format!("{rel_str}/"), options)
                    .map_err(|e| format!("添加文件夹失败 [{rel_str}]: {e}"))?;
            } else {
                let mut f = std::fs::File::open(&entry)
                    .map_err(|e| format!("打开文件失败 [{entry:?}]: {e}"))?;
                let mut buf = Vec::new();
                f.read_to_end(&mut buf)
                    .map_err(|e| format!("读取文件失败 [{entry:?}]: {e}"))?;
                writer
                    .start_file(&rel_str, options)
                    .map_err(|e| format!("添加文件失败 [{rel_str}]: {e}"))?;
                writer
                    .write_all(&buf)
                    .map_err(|e| format!("写入 zip 失败 [{rel_str}]: {e}"))?;
            }
        }
    } else if src_resolved.is_file() {
        let name = src_resolved
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut f =
            std::fs::File::open(&src_resolved).map_err(|e| format!("打开文件失败 [{src}]: {e}"))?;
        let mut buf = Vec::new();
        f.read_to_end(&mut buf)
            .map_err(|e| format!("读取文件失败 [{src}]: {e}"))?;
        writer
            .start_file(&name, options)
            .map_err(|e| format!("添加文件失败 [{name}]: {e}"))?;
        writer
            .write_all(&buf)
            .map_err(|e| format!("写入 zip 失败 [{name}]: {e}"))?;
    } else {
        return Err(format!("路径不存在: {src}"));
    }

    writer
        .finish()
        .map_err(|e| format!("完成 zip 写入失败 [{dest}]: {e}"))?;
    Ok(format!("已打包: {src} → {dest}"))
}

pub fn decompress_zip(sandbox: &Sandbox, src: &str, dest: &str) -> Result<String, String> {
    let src_resolved = sandbox.resolve(src)?;
    let dest_resolved = sandbox.resolve(dest)?;
    ensure_parent_dir(&dest_resolved)?;

    let file = std::fs::File::open(&src_resolved)
        .map_err(|e| format!("打开 zip 文件失败 [{src}]: {e}"))?;
    let mut archive =
        zip::ZipArchive::new(file).map_err(|e| format!("解析 zip 文件失败 [{src}]: {e}"))?;

    let mut count = 0u64;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| e.to_string())?;
        let outpath = dest_resolved.join(entry.mangled_name());
        if entry.name().ends_with('/') {
            std::fs::create_dir_all(&outpath)
                .map_err(|e| format!("创建目录失败 [{outpath:?}]: {e}"))?;
        } else {
            ensure_parent_dir(&outpath)?;
            let mut f = std::fs::File::create(&outpath)
                .map_err(|e| format!("创建文件失败 [{outpath:?}]: {e}"))?;
            std::io::copy(&mut entry, &mut f)
                .map_err(|e| format!("写入文件失败 [{outpath:?}]: {e}"))?;
        }
        count += 1;
    }
    Ok(format!("已解压 {} 项到: {dest}", count))
}

pub fn compress_to_tar_gz(sandbox: &Sandbox, src: &str, dest: &str) -> Result<String, String> {
    let src_resolved = sandbox.resolve(src)?;
    let dest_resolved = sandbox.resolve(dest)?;
    ensure_parent_dir(&dest_resolved)?;

    let entries = if src_resolved.is_dir() {
        walk_dir(&src_resolved).map_err(|e| e.to_string())?
    } else {
        vec![src_resolved.clone()]
    };

    let out = std::fs::File::create(&dest_resolved)
        .map_err(|e| format!("创建 tar.gz 失败 [{dest}]: {e}"))?;
    let enc = flate2::write::GzEncoder::new(out, flate2::Compression::default());
    let mut tar = tar::Builder::new(enc);

    if src_resolved.is_dir() {
        for entry in entries {
            if entry == dest_resolved {
                continue;
            }
            let rel = entry
                .strip_prefix(&src_resolved)
                .map_err(|_| "路径解析失败")?;
            let rel_str = rel.to_string_lossy();
            if rel_str.is_empty() {
                continue;
            }
            tar.append_path_with_name(&entry, rel_str.to_string())
                .map_err(|e| format!("添加文件到 tar 失败 [{entry:?}]: {e}"))?;
        }
    } else if src_resolved.is_file() {
        let name = src_resolved
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default();
        tar.append_path_with_name(&src_resolved, &name)
            .map_err(|e| format!("添加文件到 tar 失败: {e}"))?;
    } else {
        return Err(format!("路径不存在: {src}"));
    }

    let enc = tar
        .into_inner()
        .map_err(|e| format!("关闭 tar 失败: {e}"))?;
    enc.finish().map_err(|e| format!("关闭 gzip 失败: {e}"))?;
    Ok(format!("已打包: {src} → {dest}"))
}

pub fn decompress_tar_gz(sandbox: &Sandbox, src: &str, dest: &str) -> Result<String, String> {
    let src_resolved = sandbox.resolve(src)?;
    let dest_resolved = sandbox.resolve(dest)?;
    ensure_parent_dir(&dest_resolved)?;

    let file = std::fs::File::open(&src_resolved)
        .map_err(|e| format!("打开 tar.gz 文件失败 [{src}]: {e}"))?;
    let dec = flate2::read::GzDecoder::new(file);
    let mut tar = tar::Archive::new(dec);
    tar.unpack(&dest_resolved)
        .map_err(|e| format!("解压 tar.gz 失败 [{src}]: {e}"))?;
    Ok(format!("已解压 tar.gz 到: {dest}"))
}

fn walk_dir(dir: &Path) -> Result<Vec<PathBuf>, String> {
    let mut result = Vec::new();
    walk_dir_rec(dir, &mut result)?;
    Ok(result)
}

fn walk_dir_rec(dir: &Path, result: &mut Vec<PathBuf>) -> Result<(), String> {
    for entry in std::fs::read_dir(dir).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let path = entry.path();
        if path.is_dir() {
            walk_dir_rec(&path, result)?;
        } else {
            result.push(path);
        }
    }
    Ok(())
}

pub fn read_batch(sandbox: &Sandbox, paths: &[&str]) -> Result<Vec<(String, String)>, String> {
    paths
        .iter()
        .map(|p| {
            let content = read_text(sandbox, p)?;
            Ok((p.to_string(), content))
        })
        .collect()
}

pub fn write_batch(
    sandbox: &Sandbox,
    contents: &HashMap<String, String>,
) -> Result<Vec<String>, String> {
    contents
        .iter()
        .map(|(p, c)| write_text(sandbox, p, c).map(|_| p.clone()))
        .collect()
}

pub fn invoke(sandbox: &Sandbox, method: &str, params: &Value) -> Result<Value, String> {
    let path = params
        .get("path")
        .and_then(|v| v.as_str())
        .ok_or("缺少 path 字段")?;
    let path = path.to_string();

    match method {
        "read_text" => {
            let content = read_text(sandbox, &path)?;
            Ok(Value::Obj(vec![
                ("content".into(), Value::Str(content)),
                ("path".into(), Value::Str(path)),
            ]))
        }
        "read_bytes" => {
            let data = read_bytes(sandbox, &path)?;
            let encoded = base64_encode(&data);
            Ok(Value::Obj(vec![
                ("content".into(), Value::Str(encoded)),
                ("path".into(), Value::Str(path)),
                ("encoding".into(), Value::Str("base64".into())),
            ]))
        }
        "write_text" => {
            let content = params
                .get("content")
                .and_then(|v| v.as_str())
                .ok_or("缺少 content 字段")?;
            let result = write_text(sandbox, &path, content)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "write_bytes" => {
            let data = params
                .get("content")
                .and_then(|v| v.as_str())
                .ok_or("缺少 content 字段")?;
            let bytes = base64_decode(data).map_err(|e| format!("base64 解码失败: {e}"))?;
            let result = write_bytes(sandbox, &path, &bytes)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "delete" => {
            let result = delete(sandbox, &path)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "list" => {
            let entries = list_dir(sandbox, &path)?;
            Ok(Value::Obj(vec![
                ("path".into(), Value::Str(path)),
                (
                    "entries".into(),
                    Value::Arr(entries.iter().map(|e| Value::Str(e.clone())).collect()),
                ),
            ]))
        }
        "metadata" => metadata(sandbox, &path),
        "compress" => {
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let result = compress_to_zip(sandbox, &path, dest)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "decompress" => {
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let result = decompress_zip(sandbox, &path, dest)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "compress_tar_gz" => {
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let result = compress_to_tar_gz(sandbox, &path, dest)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "decompress_tar_gz" => {
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let result = decompress_tar_gz(sandbox, &path, dest)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "encrypt" => {
            let src = params
                .get("src")
                .and_then(|v| v.as_str())
                .ok_or("缺少 src 字段")?;
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let password = params
                .get("password")
                .and_then(|v| v.as_str())
                .ok_or("缺少 password 字段")?;
            let result = encrypt(sandbox, src, dest, password)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        "decrypt" => {
            let src = params
                .get("src")
                .and_then(|v| v.as_str())
                .ok_or("缺少 src 字段")?;
            let dest = params
                .get("dest")
                .and_then(|v| v.as_str())
                .ok_or("缺少 dest 字段")?;
            let password = params
                .get("password")
                .and_then(|v| v.as_str())
                .ok_or("缺少 password 字段")?;
            let result = decrypt(sandbox, src, dest, password)?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        _ => Err(format!("未知文件系统操作: {method}")),
    }
}

fn base64_encode(data: &[u8]) -> String {
    const CHARS: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut result = String::new();
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = chunk.get(1).copied().unwrap_or(0) as u32;
        let b2 = chunk.get(2).copied().unwrap_or(0) as u32;
        let triple = (b0 << 16) | (b1 << 8) | b2;
        result.push(CHARS[((triple >> 18) & 0x3F) as usize] as char);
        result.push(CHARS[((triple >> 12) & 0x3F) as usize] as char);
        if chunk.len() > 1 {
            result.push(CHARS[((triple >> 6) & 0x3F) as usize] as char);
        }
        if chunk.len() > 2 {
            result.push(CHARS[(triple & 0x3F) as usize] as char);
        }
    }
    let remainder = data.len() % 3;
    if remainder == 1 {
        result.push_str("==");
    } else if remainder == 2 {
        result.push('=');
    }
    result
}

fn base64_decode(data: &str) -> Result<Vec<u8>, String> {
    let lookup: [u8; 256] = {
        let mut arr = [0xFFu8; 256];
        for (i, &c) in b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            .iter()
            .enumerate()
        {
            arr[c as usize] = i as u8;
        }
        arr
    };
    let data = data.trim_end_matches('=');
    let mut result = Vec::new();
    for chunk in data.as_bytes().chunks(4) {
        if chunk.len() < 2 {
            return Err("base64 数据无效".to_string());
        }
        let b0 = lookup[chunk[0] as usize] as u32;
        let b1 = lookup[chunk[1] as usize] as u32;
        let b2 = if chunk.len() > 2 {
            lookup[chunk[2] as usize] as u32
        } else {
            0
        };
        let b3 = if chunk.len() > 3 {
            lookup[chunk[3] as usize] as u32
        } else {
            0
        };
        if b0 == 0xFF || b1 == 0xFF {
            return Err("base64 数据无效".to_string());
        }
        let triple = (b0 << 18) | (b1 << 12) | (b2 << 6) | b3;
        result.push(((triple >> 16) & 0xFF) as u8);
        if chunk.len() > 2 {
            result.push(((triple >> 8) & 0xFF) as u8);
        }
        if chunk.len() > 3 {
            result.push((triple & 0xFF) as u8);
        }
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sandbox() -> Sandbox {
        let tmp = std::env::temp_dir();
        Sandbox::new().with_allow_root(&tmp)
    }

    fn tmp_prefix() -> PathBuf {
        std::env::temp_dir()
    }

    #[test]
    fn write_and_read_text() {
        let sb = sandbox();
        let tmp = tmp_prefix();
        let p = tmp.join("yoruprism_test.txt");
        write_text(&sb, p.to_string_lossy().as_ref(), "hello").unwrap();
        assert_eq!(
            read_text(&sb, p.to_string_lossy().as_ref()).unwrap(),
            "hello"
        );
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn write_and_read_bytes() {
        let sb = sandbox();
        let tmp = tmp_prefix();
        let p = tmp.join("yoruprism_bin.bin");
        write_bytes(&sb, p.to_string_lossy().as_ref(), &[1, 2, 3]).unwrap();
        assert_eq!(
            read_bytes(&sb, p.to_string_lossy().as_ref()).unwrap(),
            vec![1, 2, 3]
        );
        let _ = std::fs::remove_file(&p);
    }

    #[test]
    fn delete_file() {
        let sb = sandbox();
        let tmp = tmp_prefix();
        let p = tmp.join("yoruprism_del.txt");
        write_text(&sb, p.to_string_lossy().as_ref(), "x").unwrap();
        assert!(delete(&sb, p.to_string_lossy().as_ref()).is_ok());
        assert!(!p.exists());
    }

    #[test]
    fn list_dir_entries() {
        let sb = sandbox();
        let tmp = tmp_prefix();
        let dir = tmp.join("yoruprism_list_test");
        let _ = std::fs::create_dir_all(&dir);
        let _ = std::fs::write(dir.join("a.txt"), "a");
        let _ = std::fs::write(dir.join("b.txt"), "b");
        let entries = super::list_dir(&sb, dir.to_string_lossy().as_ref()).unwrap();
        assert_eq!(entries, vec!["a.txt", "b.txt"]);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn compress_and_decompress_zip() {
        let sb = sandbox();
        let tmp = std::env::temp_dir();
        let dir = tmp.join("yoruprism_zip_test");
        let _ = std::fs::create_dir_all(&dir);
        let _ = std::fs::write(dir.join("a.txt"), "content_a");
        let _ = std::fs::write(dir.join("b.txt"), "content_b");

        let zip_path = dir.join("out.zip");
        compress_to_zip(
            &sb,
            dir.to_string_lossy().as_ref(),
            zip_path.to_string_lossy().as_ref(),
        )
        .unwrap();
        assert!(zip_path.exists());

        let out_dir = dir.join("unpacked");
        decompress_zip(
            &sb,
            zip_path.to_string_lossy().as_ref(),
            out_dir.to_string_lossy().as_ref(),
        )
        .unwrap();
        let content = read_text(&sb, out_dir.join("a.txt").to_string_lossy().as_ref()).unwrap();
        assert_eq!(content, "content_a");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn compress_and_decompress_tar_gz() {
        let sb = sandbox();
        let tmp = std::env::temp_dir();
        let dir = tmp.join("yoruprism_tar_test");
        let _ = std::fs::create_dir_all(&dir);
        let _ = std::fs::write(dir.join("x.txt"), "xx");

        let tgz_path = dir.join("out.tar.gz");
        compress_to_tar_gz(
            &sb,
            dir.to_string_lossy().as_ref(),
            tgz_path.to_string_lossy().as_ref(),
        )
        .unwrap();
        assert!(tgz_path.exists());

        let out_dir = dir.join("untgz");
        decompress_tar_gz(
            &sb,
            tgz_path.to_string_lossy().as_ref(),
            out_dir.to_string_lossy().as_ref(),
        )
        .unwrap();
        let content = read_text(&sb, out_dir.join("x.txt").to_string_lossy().as_ref()).unwrap();
        assert_eq!(content, "xx");

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn sandbox_blocks_out_of_scope() {
        let sb = Sandbox::new().with_allow_root("/allowed_only");
        let result = sb.resolve("/etc/passwd");
        assert!(result.is_err(), "应被沙箱拦截");
    }

    #[test]
    fn sanitize_removes_dotdot() {
        let sb = Sandbox::new();
        let result = sb.resolve("/allowed/foo/../bar");
        assert!(result.is_ok());
        assert_eq!(result.unwrap().to_string_lossy(), "allowed\\bar");
    }
}
