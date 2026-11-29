// Runtime settings the phone app reads and changes (GET/PUT /config), kept in $WATCHMAN_DATA/config.json.
use serde_json::{Value, json};
use std::path::Path;

pub const FILE: &str = "config.json";
const MODELS: [&str; 3] = ["haiku", "sonnet", "opus"];
const MAX_TURNS: u64 = 20;

#[derive(Clone, Debug, PartialEq)]
pub struct Config {
    pub model: String,       // Claude Code model alias for `claude -p --model`
    pub memory_turns: usize, // answers before the Claude process (and its memory) is replaced
    pub voice: String,       // Piper voice: $WATCHMAN_MODELS/<voice>.onnx
    pub linear: bool,        // the read-only Linear tool
}

impl Default for Config {
    fn default() -> Self {
        Config { model: "haiku".into(), memory_turns: 6, voice: "en_US-lessac-medium".into(), linear: true }
    }
}

impl Config {
    pub fn to_json(&self) -> Value {
        json!({"model": self.model, "memory_turns": self.memory_turns, "voice": self.voice, "linear": self.linear})
    }

    /// Self with the fields in `patch` applied; any unknown key or bad value rejects the whole patch.
    pub fn merged(&self, patch: &Value) -> Result<Config, String> {
        let obj = patch.as_object().ok_or("body must be a JSON object")?;
        let mut c = self.clone();
        for (k, v) in obj {
            match k.as_str() {
                "model" => c.model = v.as_str().filter(|m| MODELS.contains(m)).ok_or("model must be haiku, sonnet or opus")?.into(),
                "memory_turns" => {
                    c.memory_turns = v.as_u64().filter(|n| (1..=MAX_TURNS).contains(n)).ok_or(format!("memory_turns must be 1-{MAX_TURNS}"))? as usize
                }
                "voice" => c.voice = v.as_str().filter(|s| valid_voice(s)).ok_or("voice must be a Piper model name like en_US-lessac-medium")?.into(),
                "linear" => c.linear = v.as_bool().ok_or("linear must be true or false")?,
                _ => return Err(format!("unknown setting {k:?}")),
            }
        }
        Ok(c)
    }

    /// The saved config, or the defaults when there is none; a broken file is logged and ignored.
    pub fn load(dir: &Path) -> Config {
        let raw = match std::fs::read(dir.join(FILE)) {
            Ok(raw) => raw,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Config::default(),
            Err(e) => return broken(e.to_string()),
        };
        serde_json::from_slice(&raw).map_err(|e| e.to_string()).and_then(|v| Config::default().merged(&v)).unwrap_or_else(broken)
    }
}

fn broken(e: String) -> Config {
    eprintln!("config: ignoring {FILE}, using defaults: {e}");
    Config::default()
}

// A file name inside the models directory: no paths, no hidden files.
fn valid_voice(s: &str) -> bool {
    !s.is_empty() && s.len() <= 64 && !s.starts_with('.') && s.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_.".contains(&b))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn merged_applies_valid_fields_only() {
        let d = Config::default();
        let c = d.merged(&json!({"model": "sonnet", "memory_turns": 3, "voice": "en_GB-alan-low", "linear": false})).unwrap();
        assert_eq!(c, Config { model: "sonnet".into(), memory_turns: 3, voice: "en_GB-alan-low".into(), linear: false });
        assert_eq!(d.merged(&json!({})).unwrap(), d);
        assert_eq!(Config::default().merged(&d.to_json()).unwrap(), d);
        for bad in [json!([]), json!({"model": "gpt"}), json!({"memory_turns": 0}), json!({"memory_turns": 21}),
                    json!({"memory_turns": "6"}), json!({"voice": "../x"}), json!({"voice": ".hidden"}), json!({"voice": ""}),
                    json!({"linear": "yes"}), json!({"api_key": "x"}), json!({"model": "opus", "nope": 1})] {
            assert!(d.merged(&bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn load_falls_back_to_defaults() {
        let dir = std::env::temp_dir().join(format!("watchman-config-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        assert_eq!(Config::load(&dir), Config::default());
        std::fs::write(dir.join(FILE), "{not json").unwrap();
        assert_eq!(Config::load(&dir), Config::default());
        std::fs::write(dir.join(FILE), r#"{"model":"opus"}"#).unwrap();
        let c = Config::load(&dir);
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(c, Config { model: "opus".into(), ..Config::default() });
    }
}
