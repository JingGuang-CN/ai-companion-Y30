use std::collections::HashMap;

use crate::json::Value;

#[derive(Debug, Clone)]
pub struct DeviceState {
    pub device_id: String,
    pub name: String,
    pub device_type: String, // "light", "switch", "thermostat", "curtain", "camera"
    pub online: bool,
    pub state: HashMap<String, Value>,
}

#[derive(Debug, Clone, Default)]
pub struct HomeSandbox {
    devices: HashMap<String, DeviceState>,
    allowed_ids: Vec<String>,
    adapter: String, // "mqtt", "http", "zwave"
}

impl HomeSandbox {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn with_adapter(mut self, adapter: &str) -> Self {
        self.adapter = adapter.to_string();
        self
    }

    pub fn register_device(&mut self, device: DeviceState) {
        self.devices.insert(device.device_id.clone(), device);
    }

    pub fn allow_device(mut self, device_id: impl Into<String>) -> Self {
        self.allowed_ids.push(device_id.into());
        self
    }

    pub fn list_devices(&self) -> Vec<&DeviceState> {
        self.devices.values().collect()
    }

    pub fn get_state(&self, device_id: &str) -> Result<&DeviceState, String> {
        self.devices
            .get(device_id)
            .ok_or_else(|| format!("设备不存在: {device_id}"))
    }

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

    pub fn control_batch(
        &self,
        commands: &[(String, String, HashMap<String, Value>)],
    ) -> Vec<Value> {
        commands
            .iter()
            .map(|(device_id, action, params)| {
                self.control(device_id, action, params)
                    .unwrap_or_else(|error| {
                        Value::Obj(vec![
                            ("device_id".into(), Value::Str(device_id.clone())),
                            ("action".into(), Value::Str(action.clone())),
                            ("error".into(), Value::Str(error)),
                            ("status".into(), Value::Str("error".into())),
                        ])
                    })
            })
            .collect()
    }
}

pub fn invoke(sandbox: &HomeSandbox, method: &str, params: &Value) -> Result<Value, String> {
    match method {
        "list" => {
            let devices: Vec<Value> = sandbox
                .list_devices()
                .iter()
                .map(|device| {
                    let mut fields: Vec<(String, Value)> = vec![
                        ("device_id".into(), Value::Str(device.device_id.clone())),
                        ("name".into(), Value::Str(device.name.clone())),
                        ("type".into(), Value::Str(device.device_type.clone())),
                        ("online".into(), Value::Bool(device.online)),
                    ];
                    fields.extend(device.state.clone());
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
                (
                    "state".into(),
                    Value::Obj(device.state.clone().into_iter().collect()),
                ),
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
                Some(Value::Obj(fields)) => fields.clone().into_iter().collect(),
                _ => HashMap::new(),
            };
            sandbox.control(device_id, action, &params_map)
        }
        "control_batch" => {
            let commands = match params.get("commands") {
                Some(Value::Arr(items)) => items
                    .iter()
                    .filter_map(|command| {
                        let obj = match command {
                            Value::Obj(ref fields) => fields,
                            _ => return None,
                        };
                        let device_id = obj
                            .iter()
                            .find(|(key, _)| key == "device_id")?
                            .1
                            .as_str()?
                            .to_string();
                        let action = obj
                            .iter()
                            .find(|(key, _)| key == "action")?
                            .1
                            .as_str()?
                            .to_string();
                        let param_fields: Vec<(String, Value)> = obj
                            .iter()
                            .find(|(key, _)| key == "params")
                            .map(|(_, value)| match value {
                                Value::Obj(fields) => fields.clone(),
                                _ => vec![],
                            })
                            .unwrap_or_default();
                        let params_map: HashMap<String, Value> = param_fields.into_iter().collect();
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
        let mut sandbox = HomeSandbox::new();
        sandbox.register_device(DeviceState {
            device_id: "light_01".to_string(),
            name: "客厅灯".to_string(),
            device_type: "light".to_string(),
            online: true,
            state: {
                let mut state = HashMap::new();
                state.insert("on".into(), Value::Bool(true));
                state.insert("brightness".into(), Value::Num(80.0));
                state
            },
        });
        let devices = sandbox.list_devices();
        assert_eq!(devices.len(), 1);
        assert_eq!(devices[0].name, "客厅灯");
    }

    #[test]
    fn control_is_honest_without_real_channel() {
        let mut sandbox = HomeSandbox::new();
        sandbox.register_device(DeviceState {
            device_id: "light_01".to_string(),
            name: "客厅灯".to_string(),
            device_type: "light".to_string(),
            online: true,
            state: HashMap::new(),
        });
        let mut params = HashMap::new();
        params.insert("on".into(), Value::Bool(false));
        assert!(sandbox.control("light_01", "set", &params).is_err());
    }
}
