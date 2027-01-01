//! 家电控制服务：通过 MQTT/HTTP/API 控制智能家居设备。
//!
//! 插件通过 `core.host.home.*` 调用。
//! 实际设备通信协议（Zigbee/Z-Wave/Matter/HTTP）由具体实现提供。

use std::collections::HashMap;

use crate::json::Value;

/// 家电设备状态。
#[derive(Debug, Clone)]
pub struct DeviceState {
    pub device_id: String,
    pub name: String,
    pub device_type: String, // "light", "switch", "thermostat", "curtain", "camera"
    pub online: bool,
    pub state: HashMap<String, Value>,
}

/// 家电控制沙箱（限制可控制的设备）。
#[derive(Debug, Clone, Default)]
pub struct HomeSandbox {
    /// 已注册的可用设备。
    devices: HashMap<String, DeviceState>,
    /// 允许控制的设备 ID 列表（空 = 全部）。
    allowed_ids: Vec<String>,
    /// 控制协议适配器（模拟）。
    adapter: String, // "mqtt", "http", "zwave"
}

impl HomeSandbox {
    pub fn new() -> Self { Self::default() }

    /// 设置协议适配器。
    pub fn with_adapter(mut self, adapter: &str) -> Self {
        self.adapter = adapter.to_string();
        self
    }

    /// 注册一个设备。
    pub fn register_device(&mut self, device: DeviceState) {
        self.devices.insert(device.device_id.clone(), device);
    }

    /// 允许控制指定设备。
    pub fn allow_device(mut self, device_id: impl Into<String>) -> Self {
        self.allowed_ids.push(device_id.into());
        self
    }

    /// 列出所有设备。
    pub fn list_devices(&self) -> Vec<&DeviceState> {
        self.devices.values().collect()
    }

    /// 获取设备状态。
    pub fn get_state(&self, device_id: &str) -> Result<&DeviceState, String> {
        self.devices
            .get(device_id)
            .ok_or_else(|| format!("设备不存在: {device_id}"))
    }

    /// 控制设备。
    ///
    /// 诚实化：真实家电控制需要已接入的协议端点（如 MQTT/HTTP 具体设备的 endpoint）。
    /// 在当前没有真实设备协议适配器时，明确报错，绝不返回假 `ok`。
    pub fn control(
        &self,
        device_id: &str,
        _action: &str,
        _params: &HashMap<String, Value>,
    ) -> Result<Value, String> {
        let device = self.get_state(device_id)?;
        if !device.online {
            return Err(format!("设备离线: {device_id}"));
        }
        Err(format!(
            "设备 {device_id} 未接入真实控制通道：当前 adaper='{}' 无对应的真实协议实现，请先配置 MQTT/HTTP 设备端点",
            self.adapter
        ))
    }

    /// 批量控制多个设备（每项独立返回结果，不伪造 ok）。
    pub fn control_batch(
        &self,
        commands: &[(String, String, HashMap<String, Value>)],
    ) -> Vec<Value> {
        commands
            .iter()
            .map(|(id, action, params)| {
                self.control(id, action, params).unwrap_or_else(|e| {
                    Value::Obj(vec![
                        ("device_id".into(), Value::Str(id.clone())),
                        ("action".into(), Value::Str(action.clone())),
                        ("error".into(), Value::Str(e)),
                        ("status".into(), Value::Str("error".into())),
                    ])
                })
            })
            .collect()
    }
}

// ─── RPC 入口 ─────────────────────────────────────────────────────────────

pub fn invoke(
    sandbox: &HomeSandbox,
    method: &str,
    params: &Value,
) -> Result<Value, String> {
    match method {
        "list" => {
            let devices: Vec<Value> = sandbox
                .list_devices()
                .iter()
                .map(|d| {
                    let mut fields: Vec<(String, Value)> = vec![
                        ("device_id".into(), Value::Str(d.device_id.clone())),
                        ("name".into(), Value::Str(d.name.clone())),
                        ("type".into(), Value::Str(d.device_type.clone())),
                        ("online".into(), Value::Bool(d.online)),
                    ];
                    fields.extend(d.state.clone().into_iter().map(|(k, v)| (k, v)));
                    Value::Obj(fields)
                })
                .collect();
            Ok(Value::Obj(vec![("devices".into(), Value::Arr(devices))]))
        }
        "get" => {
            let device_id = params
                .get("device_id")
                .and_then(|v| v.as_str())
                .ok_or("缺少 device_id 字段")?;
            let device = sandbox.get_state(device_id)?;
            Ok(Value::Obj(vec![
                ("device_id".into(), Value::Str(device_id.to_string())),
                ("name".into(), Value::Str(device.name.clone())),
                ("type".into(), Value::Str(device.device_type.clone())),
                ("online".into(), Value::Bool(device.online)),
                ("state".into(), Value::Obj(device.state.clone().into_iter().collect())),
            ]))
        }
        "control" => {
            let device_id = params
                .get("device_id")
                .and_then(|v| v.as_str())
                .ok_or("缺少 device_id 字段")?;
            let action = params
                .get("action")
                .and_then(|v| v.as_str())
                .ok_or("缺少 action 字段")?;
            let params_map: HashMap<String, Value> = match params.get("params") {
                Some(Value::Obj(m)) => m.clone().into_iter().collect(),
                _ => HashMap::new(),
            };
            sandbox.control(device_id, action, &params_map)
        }
        "control_batch" => {
            let commands = match params.get("commands") {
                Some(Value::Arr(arr)) => arr
                    .iter()
                    .filter_map(|c| {
                        let obj = match c {
                            Value::Obj(ref m) => m,
                            _ => return None,
                        };
                        let device_id = obj.iter().find(|(k, _)| k == "device_id")?.1.as_str()?.to_string();
                        let action = obj.iter().find(|(k, _)| k == "action")?.1.as_str()?.to_string();
                        let params_vec: Vec<(String, Value)> = obj.iter()
                            .find(|(k, _)| k == "params")
                            .map(|(_, v)| match v {
                                Value::Obj(m) => m.clone(),
                                _ => vec![],
                            })
                            .unwrap_or_default();
                        let params_map: HashMap<String, Value> = params_vec.into_iter().collect();
                        Some((device_id, action, params_map))
                    })
                    .collect::<Vec<_>>(),
                _ => vec![],
            };
            let results = sandbox.control_batch(&commands);
            Ok(Value::Obj(vec![("results".into(), Value::Arr(results))]))
        }
        _ => Err(format!("未知家电操作: {method}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn register_and_list() {
        let mut sb = HomeSandbox::new();
        sb.register_device(DeviceState {
            device_id: "light_01".to_string(),
            name: "客厅灯".to_string(),
            device_type: "light".to_string(),
            online: true,
            state: {
                let mut m = HashMap::new();
                m.insert("on".into(), Value::Bool(true));
                m.insert("brightness".into(), Value::Num(80.0));
                m
            },
        });
        let devices = sb.list_devices();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].name, "客厅灯");
    }

    #[test]
    fn control_is_honest_without_real_channel() {
        let mut sb = HomeSandbox::new();
        sb.register_device(DeviceState {
            device_id: "light_01".to_string(),
            name: "客厅灯".to_string(),
            device_type: "light".to_string(),
            online: true,
            state: HashMap::new(),
        });
        let mut params = HashMap::new();
        params.insert("on".into(), Value::Bool(false));
        // 没有真实设备协议端点时必须如实报错，绝不返回假 ok。
        assert!(sb.control("light_01", "set", &params).is_err());
    }
}
