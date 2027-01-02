use std::collections::HashMap;

use crate::json::{parse, Value};

#[derive(Debug, Clone, Default)]
pub struct NetworkSandbox {
    allow_domains: Vec<String>,
    deny_domains: Vec<String>,
    max_body_bytes: usize,
    timeout_secs: u64,
    user_agent: String,
}

impl NetworkSandbox {
    pub fn new() -> Self {
        Self {
            max_body_bytes: 50 * 1024 * 1024, // 50MB
            timeout_secs: 30,
            user_agent: "yoruprism-host/0.0.1".to_string(),
            ..Default::default()
        }
    }

    pub fn allow_domain(mut self, domain: impl Into<String>) -> Self {
        self.allow_domains.push(domain.into());
        self
    }

    pub fn deny_domain(mut self, domain: impl Into<String>) -> Self {
        self.deny_domains.push(domain.into());
        self
    }

    pub fn with_max_body(mut self, bytes: usize) -> Self {
        self.max_body_bytes = bytes;
        self
    }

    pub fn with_timeout(mut self, secs: u64) -> Self {
        self.timeout_secs = secs;
        self
    }

    pub fn with_user_agent(mut self, user_agent: impl Into<String>) -> Self {
        self.user_agent = user_agent.into();
        self
    }

    pub fn check_url(&self, url: &str) -> Result<(), String> {
        let url = url.trim();
        if !url.starts_with("http://") && !url.starts_with("https://") {
            return Err(format!(
                "URL 格式无效（需 http:// 或 https:// 协议）: {url}"
            ));
        }
        let host = extract_host(url).ok_or_else(|| format!("URL 格式无效: {url}"))?;

        if is_internal_host(&host) {
            return Err(format!("禁止访问内网地址: {host}"));
        }

        for deny in &self.deny_domains {
            if host.contains(deny) || host.ends_with(deny) {
                return Err(format!("域名被禁止访问: {host} (匹配规则: {deny})"));
            }
        }

        if !self.allow_domains.is_empty() {
            let allowed = self.allow_domains.iter().any(|allowed_domain| {
                host.contains(allowed_domain) || host.ends_with(allowed_domain)
            });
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

fn extract_host(url: &str) -> Option<String> {
    let without_scheme = if let Some(scheme_end) = url.find("://") {
        &url[scheme_end + 3..]
    } else {
        url
    };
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

pub fn invoke(sandbox: &NetworkSandbox, op: &str, params: &Value) -> Result<Value, String> {
    let url = params
        .get("url")
        .and_then(|value| value.as_str())
        .ok_or("缺少 url 参数")?
        .to_string();

    sandbox.check_url(&url)?;

    let headers = extract_string_map(params, "headers");
    let body_text = params.get("body").and_then(|value| value.as_str());
    let form_map = extract_string_map(params, "form");
    let files_map = extract_files_map(params, "files");

    let client = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(sandbox.timeout_secs))
        .user_agent(&sandbox.user_agent)
        .build()
        .map_err(|e| format!("HTTP 客户端初始化失败: {e}"))?;

    let result = match op {
        "get" => execute_get(&client, &url, &headers),
        "post" => execute_post(&client, &url, &headers, body_text, &form_map, &files_map),
        "put" => execute_put(&client, &url, &headers, body_text, &form_map, &files_map),
        "delete" => execute_delete(&client, &url, &headers),
        "patch" => execute_patch(&client, &url, &headers, body_text, &form_map, &files_map),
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
                    Ok(text) => match parse(text) {
                        Ok(value) => value,
                        Err(_) => Value::Str(text.to_string()),
                    },
                    Err(_) => Value::Str(String::from_utf8_lossy(&bytes).to_string()),
                }
            } else {
                Value::Str(String::from_utf8_lossy(&bytes).to_string())
            };

            let header_values = Value::Arr(
                headers
                    .iter()
                    .map(|(key, value)| {
                        Value::Obj(vec![
                            ("key".into(), Value::Str(key.clone())),
                            ("value".into(), Value::Str(value.clone())),
                        ])
                    })
                    .collect(),
            );

            Ok(Value::Obj(vec![
                ("status".into(), Value::Num(status as f64)),
                ("content_type".into(), Value::Str(content_type)),
                ("body".into(), body_value),
                ("headers".into(), header_values),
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
    let mut request = client.get(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let response = request.send().map_err(|e| format!("GET 请求失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
}

fn execute_post(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut request = client.post(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let request = if !files.is_empty() {
        let mut multipart = reqwest::blocking::multipart::Form::new();
        for (name, (data, filename)) in files {
            let part =
                reqwest::blocking::multipart::Part::bytes(data.clone()).file_name(filename.clone());
            multipart = multipart.part(name.clone(), part);
        }
        for (key, value) in form {
            multipart = multipart.text(key.clone(), value.clone());
        }
        request.multipart(multipart)
    } else if let Some(text) = body {
        request.body(text.as_bytes().to_vec())
    } else if !form.is_empty() {
        request.form(form)
    } else {
        request
    };
    let response = request.send().map_err(|e| format!("POST 请求失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
}

fn execute_put(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    _files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut request = client.put(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let request = if let Some(text) = body {
        request.body(text.as_bytes().to_vec())
    } else if !form.is_empty() {
        request.form(form)
    } else {
        request
    };
    let response = request.send().map_err(|e| format!("PUT 请求失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
}

fn execute_delete(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut request = client.delete(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let response = request
        .send()
        .map_err(|e| format!("DELETE 请求失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
}

fn execute_patch(
    client: &reqwest::blocking::Client,
    url: &str,
    headers: &HashMap<String, String>,
    body: Option<&str>,
    form: &HashMap<String, String>,
    _files: &HashMap<String, (Vec<u8>, String)>,
) -> Result<(u16, String, Vec<u8>), String> {
    let mut request = client.patch(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let request = if let Some(text) = body {
        request.body(text.as_bytes().to_vec())
    } else if !form.is_empty() {
        request.form(form)
    } else {
        request
    };
    let response = request.send().map_err(|e| format!("PATCH 请求失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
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
        let part =
            reqwest::blocking::multipart::Part::bytes(data.clone()).file_name(filename.clone());
        multipart = multipart.part(name.clone(), part);
    }
    for (key, value) in form {
        multipart = multipart.text(key.clone(), value.clone());
    }
    let mut request = client.post(url);
    for (key, value) in headers {
        request = request.header(key, value);
    }
    let response = request
        .multipart(multipart)
        .send()
        .map_err(|e| format!("上传失败: {e}"))?;
    Ok((
        response.status().as_u16(),
        response
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .map(|value| value.to_str().unwrap_or("").to_string())
            .unwrap_or_default(),
        response
            .bytes()
            .map_err(|e| format!("读取响应失败: {e}"))?
            .to_vec(),
    ))
}

fn extract_string_map(params: &Value, key: &str) -> HashMap<String, String> {
    match params.get(key) {
        Some(Value::Obj(fields)) => fields
            .iter()
            .filter_map(|(key, value)| value.as_str().map(|text| (key.clone(), text.to_string())))
            .collect(),
        _ => HashMap::new(),
    }
}

fn extract_files_map(params: &Value, key: &str) -> HashMap<String, (Vec<u8>, String)> {
    match params.get(key) {
        Some(Value::Obj(fields)) => {
            let mut map = HashMap::new();
            for (name, value) in fields {
                if let Value::Arr(parts) = value {
                    if parts.len() >= 2 {
                        let data = match &parts[0] {
                            Value::Str(text) => text.as_bytes().to_vec(),
                            Value::Arr(inner) => inner
                                .iter()
                                .filter_map(|byte| byte.as_u64().map(|number| number as u8))
                                .collect(),
                            _ => Vec::new(),
                        };
                        let filename = match &parts[1] {
                            Value::Str(text) => text.clone(),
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
        let sandbox = NetworkSandbox::new();
        assert!(sandbox
            .check_url("https://api.openai.com/v1/chat/completions")
            .is_ok());
    }

    #[test]
    fn sandbox_blocks_loopback() {
        let sandbox = NetworkSandbox::new();
        assert!(sandbox.check_url("http://localhost:8080/api").is_err());
        assert!(sandbox.check_url("http://127.0.0.1:8080/api").is_err());
        assert!(sandbox.check_url("http://192.168.1.1/api").is_err());
    }

    #[test]
    fn sandbox_respects_deny_list() {
        let sandbox = NetworkSandbox::new().deny_domain("example.com");
        assert!(sandbox.check_url("https://api.example.com/v1").is_err());
    }

    #[test]
    fn sandbox_respects_allow_list() {
        let sandbox = NetworkSandbox::new().allow_domain("api.github.com");
        assert!(sandbox.check_url("https://api.github.com/repos").is_ok());
        assert!(sandbox.check_url("https://api.openai.com/v1").is_err());
    }

    #[test]
    fn sandbox_blocks_invalid_url() {
        let sandbox = NetworkSandbox::new();
        assert!(sandbox.check_url("not-a-url").is_err());
        assert!(sandbox.check_url("://missing-host").is_err());
    }

    #[test]
    fn extract_host_works() {
        assert_eq!(
            extract_host("https://api.example.com/v1"),
            Some("api.example.com".to_string())
        );
        assert_eq!(
            extract_host("http://localhost:8080"),
            Some("localhost".to_string())
        );
        assert_eq!(
            extract_host("https://github.com/user/repo?query=1"),
            Some("github.com".to_string())
        );
    }
}
