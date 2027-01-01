//! 设备服务：麦克风（音频采集）、摄像头（图像采集）、局域网（网络发现/通信）。
//!
//! 插件通过 `core.host.device.*` 调用。
//! 硬件访问需操作系统原生 API；此处提供接口层，实际实现按平台分发。

use std::net::SocketAddr;

use crate::hardware;
use crate::json::Value;

/// 设备服务沙箱（限制访问的设备类型和范围）。
#[derive(Debug, Clone, Default)]
pub struct DeviceSandbox {
    /// 允许的音频输入设备索引（空 = 使用默认）。
    audio_input_devices: Vec<String>,
    /// 允许的摄像头索引（空 = 使用默认）。
    camera_devices: Vec<String>,
    /// 是否允许主动扫描（ping）。
    allow_scan: bool,
}

impl DeviceSandbox {
    pub fn new() -> Self { Self::default() }

    pub fn allow_audio_device(mut self, device: impl Into<String>) -> Self {
        self.audio_input_devices.push(device.into());
        self
    }

    pub fn allow_camera(mut self, device: impl Into<String>) -> Self {
        self.camera_devices.push(device.into());
        self
    }

    pub fn allow_scan(mut self, allow: bool) -> Self {
        self.allow_scan = allow;
        self
    }

    /// 列出可用音频输入设备（真实枚举，来自 Windows MEDIA 设备类）。
    ///
    /// 能力边界：WMI 只能到「设备类」粒度。精确的音频输入/输出端点（如接线到哪个 Level 的
    /// 录音设备）由前端 WebRTC 的 `navigator.mediaDevices.enumerateDevices` 提供，
    /// host 不再伪造端点。
    pub fn list_audio_inputs(&self) -> Result<Vec<Value>, String> {
        let script = r#"
try {
  $sw = [System.IO.StreamWriter]::new('{{Y30_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
  Get-PnpDevice -PresentOnly -Class MEDIA | Where-Object { $_.Status -eq 'OK' } | ForEach-Object { $sw.WriteLine($_.FriendlyName) }
  $sw.Close()
} catch {}
"#;
        let names = hardware::run_powershell_lines(script)?;
        Ok(names
            .into_iter()
            .enumerate()
            .map(|(i, name)| {
                Value::Obj(vec![
                    ("name".into(), Value::Str(name)),
                    ("index".into(), Value::Num(i as f64)),
                    ("granularity".into(), Value::Str("device-class".into())),
                ])
            })
            .collect())
    }

    /// 列出可用摄像头（真实枚举，来自 Windows Camera 设备类；无则返回空列表）。
    pub fn list_cameras(&self) -> Result<Vec<Value>, String> {
        let script = r#"
try {
  $sw = [System.IO.StreamWriter]::new('{{Y30_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
  Get-PnpDevice -PresentOnly -Class Camera | Where-Object { $_.Status -eq 'OK' } | ForEach-Object { $sw.WriteLine($_.FriendlyName) }
  $sw.Close()
} catch {}
"#;
        let names = hardware::run_powershell_lines(script)?;
        Ok(names
            .into_iter()
            .enumerate()
            .map(|(i, name)| {
                Value::Obj(vec![
                    ("name".into(), Value::Str(name)),
                    ("index".into(), Value::Num(i as f64)),
                    ("granularity".into(), Value::Str("device-class".into())),
                ])
            })
            .collect())
    }

    // 采集能力自 v0.1 探针结论起已移交前端 WebRTC：host 不再持有实时媒体流，
    // 因此这里不提供假的采集会话，统一诚实报错，由插件引导用户走前端采集。

    /// 开始音频采集：不再支持（媒体采集移交前端 WebRTC）。
    pub fn start_audio_capture(
        &self,
        _device_index: u32,
        _sample_rate: u32,
    ) -> Result<u64, String> {
        Err("音频采集已移交前端 WebRTC（navigator.mediaDevices.getUserMedia），host 不采集".to_string())
    }

    /// 停止音频采集：不再支持。
    pub fn stop_audio_capture(&self, _session_id: u64) -> Result<(), String> {
        Err("音频采集已移交前端 WebRTC，host 不采集".to_string())
    }

    /// 开始摄像头采集：不再支持。
    pub fn start_camera_capture(&self, _device_index: u32) -> Result<u64, String> {
        Err("摄像头采集已移交前端 WebRTC，host 不采集".to_string())
    }

    /// 停止摄像头采集：不再支持。
    pub fn stop_camera_capture(&self, _session_id: u64) -> Result<(), String> {
        Err("摄像头采集已移交前端 WebRTC，host 不采集".to_string())
    }

    /// 局域网设备发现：当前未实现真实 ARP/ICMP 扫描，诚实报错而非返回假地址。
    pub fn scan_lan(&self, _subnet: &str) -> Result<Vec<Value>, String> {
        Err("局域网扫描未实现（需真实 raw-socket / ARP 驱动），不再返回伪造地址".to_string())
    }

    /// 发送局域网消息（UDP/TCP）。
    pub fn send_lan_message(
        &self,
        target: &str,
        port: u16,
        data: &[u8],
    ) -> Result<String, String> {
        let addr: SocketAddr = format!("{target}:{port}")
            .parse()
            .map_err(|e| format!("目标地址无效: {e}"))?;
        // 使用 UDP 发送（无连接）
        let socket = std::net::UdpSocket::bind("0.0.0.0:0")
            .map_err(|e| format!("绑定 socket 失败: {e}"))?;
        socket
            .send_to(data, addr)
            .map_err(|e| format!("发送失败: {e}"))?;
        Ok("sent".to_string())
    }
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    sandbox: &DeviceSandbox,
    method: &str,
    params: &Value,
) -> Result<Value, String> {
    match method {
        "list_audio_inputs" => {
            let devices = sandbox.list_audio_inputs()?;
            Ok(Value::Obj(vec![("devices".into(), Value::Arr(devices))]))
        }
        "list_cameras" => {
            let cameras = sandbox.list_cameras()?;
            Ok(Value::Obj(vec![("cameras".into(), Value::Arr(cameras))]))
        }
        "start_audio_capture" => {
            let idx = params
                .get("device_index")
                .and_then(|v| v.as_u64())
                .unwrap_or(0) as u32;
            let sr = params
                .get("sample_rate")
                .and_then(|v| v.as_u64())
                .unwrap_or(44100) as u32;
            let id = sandbox.start_audio_capture(idx, sr)?;
            Ok(Value::Obj(vec![
                ("session_id".into(), Value::Num(id as f64)),
                ("sample_rate".into(), Value::Num(sr as f64)),
            ]))
        }
        "stop_audio_capture" => {
            let id = params
                .get("session_id")
                .and_then(|v| v.as_u64())
                .ok_or("缺少 session_id")?;
            sandbox.stop_audio_capture(id)?;
            Ok(Value::Obj(vec![("status".into(), Value::Str("stopped".into()))]))
        }
        "start_camera_capture" => {
            let idx = params
                .get("device_index")
                .and_then(|v| v.as_u64())
                .unwrap_or(0) as u32;
            let id = sandbox.start_camera_capture(idx)?;
            Ok(Value::Obj(vec![("session_id".into(), Value::Num(id as f64))]))
        }
        "stop_camera_capture" => {
            let id = params
                .get("session_id")
                .and_then(|v| v.as_u64())
                .ok_or("缺少 session_id")?;
            sandbox.stop_camera_capture(id)?;
            Ok(Value::Obj(vec![("status".into(), Value::Str("stopped".into()))]))
        }
        "scan_lan" => {
            let subnet = params
                .get("subnet")
                .and_then(|v| v.as_str())
                .ok_or("缺少 subnet 字段")?;
            let devices = sandbox.scan_lan(subnet)?;
            Ok(Value::Obj(vec![
                ("subnet".into(), Value::Str(subnet.to_string())),
                ("devices".into(), Value::Arr(devices)),
            ]))
        }
        "send_lan_message" => {
            let target = params
                .get("target")
                .and_then(|v| v.as_str())
                .ok_or("缺少 target 字段")?;
            let port = params
                .get("port")
                .and_then(|v| v.as_u64())
                .ok_or("缺少 port 字段")? as u16;
            let data = params
                .get("data")
                .and_then(|v| v.as_str())
                .ok_or("缺少 data 字段")?;
            let result = sandbox.send_lan_message(target, port, data.as_bytes())?;
            Ok(Value::Obj(vec![("result".into(), Value::Str(result))]))
        }
        _ => Err(format!("未知设备操作: {method}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn list_audio_inputs_returns_real_devices() {
        let sb = DeviceSandbox::new();
        let devices = sb.list_audio_inputs().unwrap();
        for d in devices {
            match d {
                Value::Obj(f) => assert!(f.iter().any(|(k, _)| k == "name")),
                _ => panic!("音频设备应为对象"),
            }
        }
    }

    #[test]
    fn list_cameras_returns_structured_or_empty() {
        // 本机可能无摄像头，真实枚举返回空列表是合法预期；不能断言非空。
        let sb = DeviceSandbox::new();
        let cameras = sb.list_cameras().unwrap();
        for c in cameras {
            match c {
                Value::Obj(f) => assert!(f.iter().any(|(k, _)| k == "name")),
                _ => panic!("摄像头应为对象"),
            }
        }
    }

    #[test]
    fn capture_is_honestly_unsupported() {
        let sb = DeviceSandbox::new();
        assert!(sb.start_audio_capture(0, 44100).is_err());
        assert!(sb.start_camera_capture(0).is_err());
    }
}
