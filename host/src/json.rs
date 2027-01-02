#[derive(Debug, Clone, PartialEq)]
pub enum Value {
    Null,
    Bool(bool),
    Num(f64),
    Str(String),
    Arr(Vec<Value>),
    Obj(Vec<(String, Value)>),
}

impl Value {
    pub fn get(&self, key: &str) -> Option<&Value> {
        match self {
            Value::Obj(fields) => fields
                .iter()
                .find(|(field_name, _)| field_name == key)
                .map(|(_, field_value)| field_value),
            _ => None,
        }
    }

    pub fn as_str(&self) -> Option<&str> {
        match self {
            Value::Str(s) => Some(s),
            _ => None,
        }
    }

    pub fn as_u64(&self) -> Option<u64> {
        match self {
            Value::Num(n) if n.fract() == 0.0 && *n >= 0.0 => Some(*n as u64),
            Value::Str(s) => s.parse::<u64>().ok(),
            _ => None,
        }
    }

    pub fn as_bool(&self) -> Option<bool> {
        match self {
            Value::Bool(b) => Some(*b),
            Value::Str(s) => match s.as_str() {
                "true" => Some(true),
                "false" => Some(false),
                _ => None,
            },
            _ => None,
        }
    }
}

impl From<&str> for Value {
    fn from(s: &str) -> Self {
        Value::Str(s.to_string())
    }
}

impl From<String> for Value {
    fn from(s: String) -> Self {
        Value::Str(s)
    }
}

impl From<bool> for Value {
    fn from(b: bool) -> Self {
        Value::Bool(b)
    }
}

impl From<u64> for Value {
    fn from(number: u64) -> Self {
        Value::Num(number as f64)
    }
}

impl From<i64> for Value {
    fn from(number: i64) -> Self {
        Value::Num(number as f64)
    }
}

pub fn to_string(value: &Value) -> String {
    let mut output = String::new();
    write_value(value, &mut output);
    output
}

fn write_value(value: &Value, output: &mut String) {
    match value {
        Value::Null => output.push_str("null"),
        Value::Bool(b) => output.push_str(if *b { "true" } else { "false" }),
        Value::Num(n) => {
            if n.fract() == 0.0 && n.is_finite() {
                output.push_str(&format!("{}", *n as i64));
            } else {
                output.push_str(&format!("{}", n));
            }
        }
        Value::Str(s) => write_str(s, output),
        Value::Arr(items) => {
            output.push('[');
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    output.push(',');
                }
                write_value(item, output);
            }
            output.push(']');
        }
        Value::Obj(fields) => {
            output.push('{');
            for (index, (key, value)) in fields.iter().enumerate() {
                if index > 0 {
                    output.push(',');
                }
                write_str(key, output);
                output.push(':');
                write_value(value, output);
            }
            output.push('}');
        }
    }
}

fn write_str(text: &str, output: &mut String) {
    output.push('"');
    for ch in text.chars() {
        match ch {
            '"' => output.push_str("\\\""),
            '\\' => output.push_str("\\\\"),
            '\n' => output.push_str("\\n"),
            '\r' => output.push_str("\\r"),
            '\t' => output.push_str("\\t"),
            ch if (ch as u32) < 0x20 => output.push_str(&format!("\\u{:04x}", ch as u32)),
            ch => output.push(ch),
        }
    }
    output.push('"');
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParseError {
    pub message: String,
}

impl std::fmt::Display for ParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message)
    }
}

pub fn parse(input: &str) -> Result<Value, ParseError> {
    let mut parser = Parser {
        bytes: input.as_bytes(),
        position: 0,
    };
    parser.skip_ws();
    let value = parser.parse_value()?;
    parser.skip_ws();
    if parser.position != parser.bytes.len() {
        return Err(ParseError {
            message: format!("末尾存在多余字符 @{}", parser.position),
        });
    }
    Ok(value)
}

struct Parser<'a> {
    bytes: &'a [u8],
    position: usize,
}

impl<'a> Parser<'a> {
    fn peek(&self) -> Option<u8> {
        self.bytes.get(self.position).copied()
    }

    fn skip_ws(&mut self) {
        while let Some(b) = self.peek() {
            if b == b' ' || b == b'\t' || b == b'\n' || b == b'\r' {
                self.position += 1;
            } else {
                break;
            }
        }
    }

    fn fail(&self, msg: &str) -> ParseError {
        ParseError {
            message: format!("{msg} @{}", self.position),
        }
    }

    fn parse_value(&mut self) -> Result<Value, ParseError> {
        match self.peek() {
            None => Err(self.fail("意外的输入末尾")),
            Some(b'{') => self.parse_object(),
            Some(b'[') => self.parse_array(),
            Some(b'"') => Ok(Value::Str(self.parse_string()?)),
            Some(b't') | Some(b'f') => self.parse_bool(),
            Some(b'n') => self.parse_null(),
            Some(b'-') | Some(b'0'..=b'9') => self.parse_number(),
            Some(other) => Err(self.fail(&format!("非法字符 '{}'", other as char))),
        }
    }

    fn parse_object(&mut self) -> Result<Value, ParseError> {
        self.position += 1; // '{'
        let mut fields = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b'}') {
            self.position += 1;
            return Ok(Value::Obj(fields));
        }
        loop {
            self.skip_ws();
            if self.peek() != Some(b'"') {
                return Err(self.fail("对象键必须为字符串"));
            }
            let key = self.parse_string()?;
            self.skip_ws();
            if self.peek() != Some(b':') {
                return Err(self.fail("对象键后缺 ':'"));
            }
            self.position += 1;
            self.skip_ws();
            let value = self.parse_value()?;
            fields.push((key, value));
            self.skip_ws();
            match self.peek() {
                Some(b',') => {
                    self.position += 1;
                }
                Some(b'}') => {
                    self.position += 1;
                    return Ok(Value::Obj(fields));
                }
                _ => return Err(self.fail("对象内缺少 ',' 或 '}'")),
            }
        }
    }

    fn parse_array(&mut self) -> Result<Value, ParseError> {
        self.position += 1; // '['
        let mut items = Vec::new();
        self.skip_ws();
        if self.peek() == Some(b']') {
            self.position += 1;
            return Ok(Value::Arr(items));
        }
        loop {
            self.skip_ws();
            let value = self.parse_value()?;
            items.push(value);
            self.skip_ws();
            match self.peek() {
                Some(b',') => {
                    self.position += 1;
                }
                Some(b']') => {
                    self.position += 1;
                    return Ok(Value::Arr(items));
                }
                _ => return Err(self.fail("数组内缺少 ',' 或 ']'")),
            }
        }
    }

    fn parse_string(&mut self) -> Result<String, ParseError> {
        debug_assert_eq!(self.peek(), Some(b'"'));
        self.position += 1;
        let mut text = String::new();
        loop {
            match self.peek() {
                None => return Err(self.fail("字符串未闭合")),
                Some(b'"') => {
                    self.position += 1;
                    return Ok(text);
                }
                Some(b'\\') => {
                    self.position += 1;
                    let esc = self.peek().ok_or_else(|| self.fail("转义后缺字符"))?;
                    self.position += 1;
                    match esc {
                        b'"' => text.push('"'),
                        b'\\' => text.push('\\'),
                        b'/' => text.push('/'),
                        b'b' => text.push('\u{0008}'),
                        b'f' => text.push('\u{000C}'),
                        b'n' => text.push('\n'),
                        b'r' => text.push('\r'),
                        b't' => text.push('\t'),
                        b'u' => {
                            let high_surrogate = self.parse_hex4()?;
                            let codepoint: u32 = if (0xD800..=0xDBFF).contains(&high_surrogate) {
                                if self.peek() == Some(b'\\')
                                    && self.bytes.get(self.position + 1) == Some(&b'u')
                                {
                                    self.position += 2;
                                    let low_surrogate = self.parse_hex4()?;
                                    0x10000
                                        + ((high_surrogate as u32 - 0xD800) << 10)
                                        + (low_surrogate as u32 - 0xDC00)
                                } else {
                                    return Err(self.fail("孤立高代理，无法解码"));
                                }
                            } else {
                                high_surrogate as u32
                            };
                            if let Some(ch) = char::from_u32(codepoint) {
                                text.push(ch);
                            } else {
                                return Err(self.fail("非法码点"));
                            }
                        }
                        other => return Err(self.fail(&format!("非法转义 '\\{}'", other as char))),
                    }
                }
                Some(b) if b < 0x80 => {
                    text.push(b as char);
                    self.position += 1;
                }
                _ => {
                    let remaining = &self.bytes[self.position..];
                    let byte_len = utf8_len(remaining[0]);
                    if remaining.len() < byte_len {
                        return Err(self.fail("非法 UTF-8"));
                    }
                    let segment = std::str::from_utf8(&remaining[..byte_len])
                        .map_err(|_| self.fail("非法 UTF-8"))?;
                    text.push_str(segment);
                    self.position += byte_len;
                }
            }
        }
    }

    fn parse_hex4(&mut self) -> Result<u16, ParseError> {
        if self.position + 4 > self.bytes.len() {
            return Err(self.fail("\\u 需 4 位十六进制"));
        }
        let mut value: u16 = 0;
        for _ in 0..4 {
            let byte = self.bytes[self.position];
            let digit = match byte {
                b'0'..=b'9' => byte - b'0',
                b'a'..=b'f' => byte - b'a' + 10,
                b'A'..=b'F' => byte - b'A' + 10,
                _ => return Err(self.fail("非法十六进制")),
            };
            value = value * 16 + digit as u16;
            self.position += 1;
        }
        Ok(value)
    }

    fn parse_bool(&mut self) -> Result<Value, ParseError> {
        let lit = if self.bytes[self.position..].starts_with(b"true") {
            self.position += 4;
            true
        } else if self.bytes[self.position..].starts_with(b"false") {
            self.position += 5;
            false
        } else {
            return Err(self.fail("非法布尔"));
        };
        Ok(Value::Bool(lit))
    }

    fn parse_null(&mut self) -> Result<Value, ParseError> {
        if self.bytes[self.position..].starts_with(b"null") {
            self.position += 4;
            Ok(Value::Null)
        } else {
            Err(self.fail("非法 null"))
        }
    }

    fn parse_number(&mut self) -> Result<Value, ParseError> {
        let start = self.position;
        if self.peek() == Some(b'-') {
            self.position += 1;
        }
        match self.peek() {
            Some(b'0') => {
                self.position += 1;
                if matches!(self.peek(), Some(b'0'..=b'9')) {
                    return Err(self.fail("前导零非法"));
                }
            }
            Some(b'1'..=b'9') => {
                while matches!(self.peek(), Some(b'0'..=b'9')) {
                    self.position += 1;
                }
            }
            _ => return Err(self.fail("非法数字")),
        }
        if self.peek() == Some(b'.') {
            self.position += 1;
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(self.fail("小数后缺数字"));
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.position += 1;
            }
        }
        if matches!(self.peek(), Some(b'e') | Some(b'E')) {
            self.position += 1;
            if matches!(self.peek(), Some(b'+') | Some(b'-')) {
                self.position += 1;
            }
            if !matches!(self.peek(), Some(b'0'..=b'9')) {
                return Err(self.fail("指数后缺数字"));
            }
            while matches!(self.peek(), Some(b'0'..=b'9')) {
                self.position += 1;
            }
        }
        let text = std::str::from_utf8(&self.bytes[start..self.position])
            .map_err(|_| self.fail("非法数字文本"))?;
        let number: f64 = text.parse().map_err(|_| self.fail("数值越界"))?;
        Ok(Value::Num(number))
    }
}

fn utf8_len(byte: u8) -> usize {
    if byte < 0x80 {
        1
    } else if byte < 0xE0 {
        2
    } else if byte < 0xF0 {
        3
    } else {
        4
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_common() {
        let doc = r#"{"a":1,"b":[true,null,"x\n"],"c":{"d":-2.5}}"#;
        let value = parse(doc).unwrap();
        assert_eq!(value.get("a").unwrap().as_u64(), Some(1));
        assert_eq!(
            value.get("b").unwrap(),
            &Value::Arr(vec![
                Value::Bool(true),
                Value::Null,
                Value::Str("x\n".into()),
            ])
        );
        assert_eq!(value.get("c").unwrap().get("d").unwrap().as_u64(), None);
        let back = parse(&to_string(&value)).unwrap();
        assert_eq!(back, value);
    }

    #[test]
    fn integer_keys_stable() {
        let doc = r#"{"id":42,"action":"activate"}"#;
        let value = parse(doc).unwrap();
        assert_eq!(value.get("id").unwrap().as_u64(), Some(42));
        assert_eq!(value.get("action").unwrap().as_str(), Some("activate"));
    }

    #[test]
    fn unicode_string() {
        let value = parse(r#""中文 ✅""#).unwrap();
        assert_eq!(value.as_str(), Some("中文 ✅"));
    }

    #[test]
    fn rejects_trailing_garbage() {
        assert!(parse(r#"{"a":1} extra"#).is_err());
    }

    #[test]
    fn rejects_malformed() {
        assert!(parse(r#"{"a":}"#).is_err());
        assert!(parse(r#"[1,2"#).is_err());
        assert!(parse(r#"tru"#).is_err());
        assert!(parse("").is_err());
    }
}
