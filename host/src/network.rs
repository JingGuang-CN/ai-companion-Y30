//! 网络服务：HTTP 请求（get/post/put/delete/patch）、文件上传、响应读取。
//!
//! 插件通过 `core.host.network.get/post/put/delete/patch/upload` 调用。
//! 所有请求必须通过沙箱域名白名单校验。

use std::collections::HashMap;

use crate::json::{parse, Value};

// ─── 沙箱 ───────────────────────────────────────────────────────────────────

/// 网络沙箱：控制可访问的域名范围。
#[derive(Debug, Clone, Default)]
pub struct NetworkSandbox {
    /// 允许访问的域名前缀列表（空列表 = 全部允许，但默认建议配置白名单）。
    allow_domains: Vec<String>,
    /// 禁止访问的域名前缀列表。
    deny_domains: Vec<String>,
    /// 最大响应体大小（字节），默认 50MB。
    max_body_bytes: usize,
    /// 请求超时（秒），默认 30s。
    timeout_secs: u64,
    /// 默认 User-Agent。
    user_agent: String,
}

impl NetworkSandbox {
    pub fn new() -> Self {
        Self {
            max_body_bytes: 50 * 1024 * 1024, // 50MB
            timeout_secs: 30,
            user_agent: "y30-host/0.0.1".to_string(),
            ..Default::default()
        }
    }

    /// 添加允许访问的域名（支持子域名匹配）。
    pub fn allow_domain(mut self, domain: impl Into<String>) -> Self {
        self.allow_domains.push(domain.into());
        self
    }

    /// 添加禁止访问的域名。
    pub fn deny_domain(mut self, domain: impl Into<String>) -> Self {
        self.deny_domains.push(domain.into());
        self
    }

    /// 设置最大响应体大小（字节）。
    pub fn with_max_body(mut self, bytes: usize) -> Self {
        self.max_body_bytes = bytes;
        self
    }

    /// 设置请求超时（秒）。
    pub fn with_timeout(mut self, secs: u64) -> Self {
        self.timeout_secs = secs;
        self
    }

    /// 设置 User-Agent。
    pub fn with_user_agent(mut self, ua: impl Into<String>) -> Self {
        self.user_agent = ua.into();
        self
    }

    /// 校验 URL 是否通过沙箱。
    pub fn check_url(&self, url: &str) -> Result<(), String> {
        // 简单解析主机名（不依赖 url crate，避免额外依赖）
        let url = url.trim();
        // 必须是有合法协议前缀的 URL
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return Err(format!("URL 格式无效（需 http:// 或 https:// 协议）: {url}"));
        }
        let host = extract_host(url)
            .ok_or_else(|| format!("URL 格式无效: {url}"))?;

        // 禁止内网地址
        if is_internal_host(&host) {
            return Err(format!("禁止访问内网地址: {host}"));
        }

        // 检查禁止列表
        for deny in &self.deny_domains {
            if host.contains(deny) || host.ends_with(deny) {
                return Err(format!("域名被禁止访问: {host} (匹配规则: {deny})"));
            }
        }

        // 检查允许列表（非空时才校验）
        if !self.allow_domains.is_empty() {
            let allowed = self
                .allow_domains
                .iter()
                .any(|allow| host.contains(allow) || host.ends_with(allow));
            if !allowed {
                return Err(format!(
                    "域名不在允许范围内: {host}（允许: {:?}）",
                    self.allow_domains
                ));
            }
        }

        Ok(())
    }
}

/// 从 URL 字符串提取主机名。
fn extract_host(url: &str) -> Option<String> {
    // 去掉协议前缀
    let without_scheme = if let Some(pos) = url.find("://") {
        &url[pos + 3..]
    } else {
        url
    };
    // 去掉路径
    let host_part = without_scheme
        .split('/')
        .next()?
        .split(':')
        .next()?
        .split('?')
        .next()?
        .trim_matches('[')
        .trim_matches(']');
    if host_part.is_empty() {
        return None;
    }
    Some(host_part.to_string())
}

/// 检查是否内网/回环地址。
fn is_internal_host(host: &str) -> bool {
    matches!(host, "localhost" | "127.0.0.1" | "::1")
        || host.starts_with("10.")
        || host.starts_with("192.168.")
        || host.starts_with("172.1")
        || host.starts_with("172.2")
        || host.starts_with("172.3")
        || host.starts_with("0.")
        || host.starts_with("169.254.")
}

// ─── 公开接口 ────────────────────────────────────────────────────────────────

/// 统一入口：根据 operation 分发到对应 HTTP 方法。
pub fn invoke(sandbox: &NetworkSandbox, op: &str, params: &Value) -> Result<Value, String> {
    let url = params
        .get("url")
        .and_then(|v| v.as_str())
        .ok_or("缺少 url 参数")?
        .to_string();

    sandbox.check_url(&url)?;

    let headers = extract_string_map(params, "headers");
    let body_str = params.get("body").and_then(|v| v.as_str());
    let form_map = extract_string_map(params, "form");
    let files_map = extract_files_map(params, "files");

    let client = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(sandbox.timeout_secs))
        .user_agent(&sandbox.user_agent)
        .build()
        .map_err(|e| format!("HTTP 客户端初始化失败: {e}"))?;

    let result = match op {
        "get" => execute_get(&client, &url, &headers),
        "post" => execute_post(&client, &url, &headers, body_str, &form_map, &files_map),
        "put" => execute_put(&client, &url, &headers, body_str, &form_map, &files_map),
        "delete" => execute_delete(&client, &url, &headers),
        "patch" => execute_patch(&client, &url, &headers, body_str, &form_map, &files_map),
        "upload" => execute_upload(&client, &url, &headers, &form_map, &files_map),
        _ => return Err(format!("不支持的网络操作: {op}")),
    };

    match result {
        Ok((status, content_type, bytes)) => {
            if bytes.len() > sandbox.max_body_bytes {
                return Err(format!(
                    "响应体过大: {} bytes（上限 {} bytes）",
                    bytes.len(),
                    sandbox.max_body_bytes
                ));
            }
            let body_value = if content_type.contains("json") {
                match std::str::from_utf8(&bytes) {
                    Ok(s) => match parse(s) {
                        Ok(v) => v,
                        Err(_) => Value::Str(s.to_string()),
                    },
                    Err(_) => Value::Str(
                        String::from_utf8_lossy(&bytes).to_string(),
                    ),
                }
            } else {
                Value::Str(String::from_utf8_lossy(&bytes).to_string())
            };

            let headers_arr = Value::Arr(
                headers
                    .iter()
                    .map(|(k, v)| {
                        Value::Obj(vec![
                            ("key".into(), Value::Str(k.clone())),
                            ("value".into(), Value::Str(v.clone())),
                        ])
                    })
                    .collect(),
            );

            Ok(Value::Obj(vec![
                ("status".into(), Value::Num(status as f64)),
                ("content_type".into(), Value::Str(content_type)),
                ("body".into(), body_value),
                ("headers".into(), headers_arr),
                ("size".into(), Value::Num(bytes.len() as f64)),
            ]))
        }
        Err(e) => Err(e),
    }
}

fn execute_get(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut req = client.get(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let resp = req.send().map_err(|e| format!("GET 请求失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn execute_post(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut req = client.post(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let req = if !files.is_empty() {
        let mut multipart = reqwest::blocking::multipart::Form::new();
        for (name, (data, filename)) in files {
            let part = reqwest::blocking::multipart::Part::bytes(data.clone())
                .file_name(filename.clone());
            multipart = multipart.part(name.clone(), part);
        }
        for (k, v) in form {
            multipart = multipart.text(k.clone(), v.clone());
        }
        req.multipart(multipart)
    } else if let Some(b) = body {
        req.body(b.as_bytes().to_vec())
    } else if !form.is_empty() {
        req.form(form)
    } else {
        req
    };
    let resp = req.send().map_err(|e| format!("POST 请求失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn execute_put(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    _files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut req = client.put(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let req = if let Some(b) = body {
        req.body(b.as_bytes().to_vec())
    } else if !form.is_empty() {
        req.form(form)
    } else {
        req
    };
    let resp = req.send().map_err(|e| format!("PUT 请求失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn execute_delete(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut req = client.delete(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let resp = req.send().map_err(|e| format!("DELETE 请求失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn execute_patch(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    _files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut req = client.patch(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let req = if let Some(b) = body {
        req.body(b.as_bytes().to_vec())
    } else if !form.is_empty() {
        req.form(form)
    } else {
        req
    };
    let resp = req.send().map_err(|e| format!("PATCH 请求失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn execute_upload(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    form: &HashMap<String, String>,
    files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut multipart = reqwest::blocking::multipart::Form::new();
    for (name, (data, filename)) in files {
        let part = reqwest::blocking::multipart::Part::bytes(data.clone())
            .file_name(filename.clone());
        multipart = multipart.part(name.clone(), part);
    }
    for (k, v) in form {
        multipart = multipart.text(k.clone(), v.clone());
    }
    let mut req = client.post(url);
    for (k, v) in headers {
        req = req.header(k, v);
    }
    let resp = req.multipart(multipart).send().map_err(|e| format!("上传失败: {e}"))?;
    Ok((resp.status().as_u16(), resp.headers().get(reqwest::header::CONTENT_TYPE).map(|v| v.to_str().unwrap_or("").to_string()).unwrap_or_default(), resp.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec()))
}

fn extract_string_map(params: &Value, key: &str) -> HashMap<String, String> {
    match params.get(key) {
        Some(Value::Obj(fields)) => fields
            .iter()
            .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
            .collect(),
        _ => HashMap::new(),
    }
}

fn extract_files_map(params: &Value, key: &str) -> HashMap<String, (Vec<u8>, String)> {
    match params.get(key) {
        Some(Value::Obj(fields)) => {
            let mut map = HashMap::new();
            for (name, val) in fields {
                if let Value::Arr(parts) = val {
                    if parts.len() >= 2 {
                        let data = match &parts[0] {
                            Value::Str(s) => s.as_bytes().to_vec(),
                            Value::Arr(inner) => inner.iter().filter_map(|b| b.as_u64().map(|n| n as u8)).collect(),
                            _ => Vec::new(),
                        };
                        let filename = match &parts[1] {
                            Value::Str(s) => s.clone(),
                            _ => "upload".to_string(),
                        };
                        map.insert(name.clone(), (data, filename));
                    }
                }
            }
            map
        }
        _ => HashMap::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sandbox_allows_public_domain() {
        let sb = NetworkSandbox::new();
        assert!(sb.check_url("https://api.openai.com/v1/chat/completions").is_ok());
    }

    #[test]
    fn sandbox_blocks_loopback() {
        let sb = NetworkSandbox::new();
        assert!(sb.check_url("http://localhost:8080/api").is_err());
        assert!(sb.check_url("http://127.0.0.1:8080/api").is_err());
        assert!(sb.check_url("http://192.168.1.1/api").is_err());
    }

    #[test]
    fn sandbox_respects_deny_list() {
        let sb = NetworkSandbox::new().deny_domain("example.com");
        assert!(sb.check_url("https://api.example.com/v1").is_err());
    }

    #[test]
    fn sandbox_respects_allow_list() {
        let sb = NetworkSandbox::new().allow_domain("api.github.com");
        assert!(sb.check_url("https://api.github.com/repos").is_ok());
        assert!(sb.check_url("https://api.openai.com/v1").is_err());
    }

    #[test]
    fn sandbox_blocks_invalid_url() {
        let sb = NetworkSandbox::new();
        assert!(sb.check_url("not-a-url").is_err());
        assert!(sb.check_url("://missing-host").is_err());
    }

    #[test]
    fn extract_host_works() {
        assert_eq!(extract_host("https://api.example.com/v1"), Some("api.example.com".to_string()));
        assert_eq!(extract_host("http://localhost:8080"), Some("localhost".to_string()));
        assert_eq!(extract_host("https://github.com/user/repo?query=1"), Some("github.com".to_string()));
    }
}
