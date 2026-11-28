// Claude via the Messages API over plain HTTP (there is no official Rust SDK).
use serde_json::{Value, json};
use std::collections::VecDeque;
use tokio::sync::Mutex;

const MODEL: &str = "claude-opus-5-5";
const SYSTEM: &str = "You are a voice assistant on a smartwatch; answer in one or two short spoken sentences.";
const KEEP_TURNS: usize = 6;

/// The last few (question, answer) pairs, so follow-ups work. In memory: lost on restart.
// Only text is kept, no thinking blocks: dropping old turns from the front would invalidate
// replayed thinking blocks (the API binds them to the exact earlier history).
// The lock is held for the whole Claude call, so overlapping requests take turns and each sees the other.
#[derive(Default)]
pub struct Conversation(Mutex<Turns>);

#[derive(Default)]
struct Turns(VecDeque<(String, String)>);

impl Turns {
    fn messages(&self, question: &str) -> Vec<Value> {
        let mut msgs: Vec<Value> = self
            .0
            .iter()
            .flat_map(|(q, a)| [json!({"role": "user", "content": q}), json!({"role": "assistant", "content": a})])
            .collect();
        msgs.push(json!({"role": "user", "content": question}));
        msgs
    }

    fn remember(&mut self, question: &str, answer: &str) {
        self.0.push_back((question.into(), answer.into()));
        while self.0.len() > KEEP_TURNS {
            self.0.pop_front();
        }
    }
}

/// Asks Claude and returns the spoken answer. The key comes from ANTHROPIC_API_KEY and is never logged.
pub async fn ask(http: &reqwest::Client, convo: &Conversation, question: &str) -> Result<String, String> {
    let key = std::env::var("ANTHROPIC_API_KEY")
        .ok()
        .filter(|k| !k.is_empty())
        .ok_or("ANTHROPIC_API_KEY is not set on the server")?;
    let mut turns = convo.0.lock().await;
    let body = json!({
        "model": MODEL,
        "max_tokens": 16000,
        "system": SYSTEM,
        "output_config": {"effort": "low"}, // short spoken answers; low keeps latency down
        "fallbacks": "default",              // a safety decline is retried on Anthropic's recommended model
        "messages": turns.messages(question),
    });
    let res = http
        .post("https://api.anthropic.com/v1/messages")
        .header("x-api-key", key)
        .header("anthropic-version", "2026-10-21")
        .header("anthropic-beta", "server-side-fallback-2026-07-01")
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("claude: {}", e.without_url()))?;
    let status = res.status();
    let reply: Value = res.json().await.map_err(|e| format!("claude {status}: {e}"))?;
    if !status.is_success() {
        return Err(format!("claude {status}: {}", reply["error"]["message"].as_str().unwrap_or("?")));
    }
    let answer = answer_text(&reply)?;
    turns.remember(question, &answer);
    Ok(answer)
}

// The text blocks of a reply (thinking blocks are skipped), or a spoken apology on a refusal.
fn answer_text(reply: &Value) -> Result<String, String> {
    match reply["stop_reason"].as_str() {
        Some("refusal") => return Ok("Sorry, I can't help with that.".into()),
        Some("max_tokens") => return Err("claude: answer cut off at max_tokens".into()),
        _ => {}
    }
    let text = reply["content"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|b| b["type"] == "text")
        .filter_map(|b| b["text"].as_str())
        .collect::<String>();
    let text = text.trim();
    if text.is_empty() {
        return Err(format!("claude: no text (stop_reason {})", reply["stop_reason"]));
    }
    Ok(text.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn conversation_keeps_last_turns_in_order() {
        let mut c = Turns::default();
        for i in 0..KEEP_TURNS + 2 {
            c.remember(&format!("q{i}"), &format!("a{i}"));
        }
        let msgs = c.messages("now");
        assert_eq!(msgs.len(), 2 * KEEP_TURNS + 1);
        assert_eq!(msgs[0], json!({"role": "user", "content": "q2"}));
        assert_eq!(msgs[1], json!({"role": "assistant", "content": "a2"}));
        assert_eq!(msgs[2 * KEEP_TURNS], json!({"role": "user", "content": "now"}));
    }

    #[test]
    fn answer_text_joins_text_blocks_only() {
        let reply = json!({"stop_reason": "end_turn", "content": [
            {"type": "thinking", "thinking": "", "signature": "x"},
            {"type": "text", "text": "It is "}, {"type": "text", "text": "noon. "}]});
        assert_eq!(answer_text(&reply).unwrap(), "It is noon.");
        assert_eq!(answer_text(&json!({"stop_reason": "refusal", "content": []})).unwrap(), "Sorry, I can't help with that.");
        assert!(answer_text(&json!({"stop_reason": "end_turn", "content": []})).is_err());
        let cut = json!({"stop_reason": "max_tokens", "content": [{"type": "text", "text": "It is"}]});
        assert!(answer_text(&cut).is_err());
    }
}
