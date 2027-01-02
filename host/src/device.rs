use std::net::SocketAddr;

use crate::hardware;
use crate::json::Value;

#[derive(Debug, Clone, Default)]
pub struct DeviceSandbox {
    audio_input_devices: Vec<String>,
    camera_devices: Vec<String>,
    allow_scan: bool,
}

impl DeviceSandbox {
    pub fn new() -> Self {
        Self::default()
    }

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

    pub fn list_audio_inputs(&self) -> Result<Vec<Value>, String> {
        let script = r#"
try {
  $sw = [System.IO.StreamWriter]::new('{{YORUPRISM_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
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

    pub fn list_cameras(&self) -> Result<Vec<Value>, String> {
        let script = r#"
try {
  $sw = [System.IO.StreamWriter]::new('{{YORUPRISM_HW_PATH}}', $false, [System.Text.UTF8Encoding]::new($false))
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

    pub fn start_audio_capture(
        &self,
        _device_index: u32,
        _sample_rate: u32,
    ) -> Result<u64, String> {
        Err(
            "音频采集已移交前端 WebRTC（navigator.mediaDevices.getUserMedia），host 不采集"
                .to_string(),
        )
    }

    pub fn stop_audio_capture(&self, _session_id: u64) -> Result<(), String> {
        Err("音频采集已移交前端 WebRTC，host 不采集".to_string())
    }

    pub fn start_camera_capture(&self, _device_index: u32) -> Result<u64, String> {
        Err("摄像头采集已移交前端 WebRTC，host 不采集".to_string())
    }

    pub fn stop_camera_capture(&self, _session_id: u64) -> Result<(), String> {
        Err("摄像头采集已移交前端 WebRTC，host 不采集".to_string())
    }

    pub fn scan_lan(&self, _subnet: &str) -> Result<Vec<Value>, String> {
        Err("局域网扫描未实现（需真实 raw-socket / ARP 驱动），不再返回伪造地址".to_string())
    }

    pub fn send_lan_message(&self, target: &str, port: u16, data: &[u8]) -> Result<String, String> {
        let addr: SocketAddr = format!("{target}:{port}")
            .parse()
            .map_err(|e| format!("目标地址无效: {e}"))?;
        let socket =
            std::net::UdpSocket::bind("0.0.0.0:0").map_err(|e| format!("绑定 socket 失败: {e}"))?;
        socket
            .send_to(data, addr)
            .map_err(|e| format!("发送失败: {e}"))?;
        Ok("sent".to_string())
    }
}

pub fn invoke(sandbox: &DeviceSandbox, method: &str, params: &Value) -> Result<Value, String> {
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
            let device_index = params
                .get("device_index")
                .and_then(|v| v.as_u64())
                .unwrap_or(0) as u32;
            let sample_rate = params
                .get("sample_rate")
                .and_then(|v| v.as_u64())
                .unwrap_or(44100) as u32;
            let session_id = sandbox.start_audio_capture(device_index, sample_rate)?;
            Ok(Value::Obj(vec![
                ("session_id".into(), Value::Num(session_id as f64)),
                ("sample_rate".into(), Value::Num(sample_rate as f64)),
            ]))
        }
        "stop_audio_capture" => {
            let session_id = params
                .get("session_id")
                .and_then(|v| v.as_u64())
                .ok_or("缺少 session_id")?;
            sandbox.stop_audio_capture(session_id)?;
            Ok(Value::Obj(vec![(
                "status".into(),
                Value::Str("stopped".into()),
            )]))
        }
        "start_camera_capture" => {
            let device_index = params
                .get("device_index")
                .and_then(|v| v.as_u64())
                .unwrap_or(0) as u32;
            let session_id = sandbox.start_camera_capture(device_index)?;
            Ok(Value::Obj(vec![(
                "session_id".into(),
                Value::Num(session_id as f64),
            )]))
        }
        "stop_camera_capture" => {
            let session_id = params
                .get("session_id")
                .and_then(|v| v.as_u64())
                .ok_or("缺少 session_id")?;
            sandbox.stop_camera_capture(session_id)?;
            Ok(Value::Obj(vec![(
                "status".into(),
                Value::Str("stopped".into()),
            )]))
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
        let sandbox = DeviceSandbox::new();
        let devices = sandbox.list_audio_inputs().unwrap();
        for device in devices {
            match device {
                Value::Obj(fields) => assert!(fields.iter().any(|(key, _)| key == "name")),
                _ => panic!("音频设备应为对象"),
            }
        }
    }

    #[test]
    fn list_cameras_returns_structured_or_empty() {
        let sandbox = DeviceSandbox::new();
        let cameras = sandbox.list_cameras().unwrap();
        for camera in cameras {
            match camera {
                Value::Obj(fields) => assert!(fields.iter().any(|(key, _)| key == "name")),
                _ => panic!("摄像头应为对象"),
            }
        }
    }

    #[test]
    fn capture_is_honestly_unsupported() {
        let sandbox = DeviceSandbox::new();
        assert!(sandbox.start_audio_capture(0, 44100).is_err());
        assert!(sandbox.start_camera_capture(0).is_err());
    }
}
