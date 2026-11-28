// Claude via the Claude Code CLI (`claude -p`), signed in as the owner: no API key on the server.
use serde_json::Value;
use std::collections::VecDeque;
use std::time::Duration;
use tokio::process::Command;
use tokio::sync::Mutex;

const MODEL: &str = "haiku"; // fastest alias; ~1.9 s per call on the server vs ~3.3 s for sonnet
const SYSTEM: &str = "You are a voice assistant on a smartwatch; answer in one or two short spoken sentences.";
const KEEP_TURNS: usize = 6;
const TIMEOUT: Duration = Duration::from_secs(30);

/// The last few (question, answer) pairs, so follow-ups work. In memory: lost on restart.
// The lock is held only to read or append, never across the CLI call, so overlapping requests
// run in parallel; each sees the turns finished before it started.
#[derive(Default)]
pub struct Conversation(Mutex<Turns>);

#[derive(Default)]
struct Turns(VecDeque<(String, String)>);

impl Turns {
    // History and question as one prompt (each CLI call is a fresh session).
    fn prompt(&self, question: &str) -> String {
        if self.0.is_empty() {
            return question.into();
        }
        let mut p = String::from("Conversation so far:\n");
        for (q, a) in &self.0 {
            p += &format!("User: {q}\nAssistant: {a}\n");
        }
        p + &format!("\nUser: {question}")
    }

    fn remember(&mut self, question: &str, answer: &str) {
        self.0.push_back((question.into(), answer.into()));
        while self.0.len() > KEEP_TURNS {
            self.0.pop_front();
        }
    }
}

/// Asks Claude and returns the spoken answer. Only real answers are remembered, not refusals or errors.
pub async fn ask(convo: &Conversation, question: &str) -> Result<String, String> {
    let prompt = convo.0.lock().await.prompt(question);
    let mut cmd = Command::new("claude");
    cmd.args(["-p", "--model", MODEL, "--output-format", "json", "--system-prompt", SYSTEM])
        // Answer only: no tools, no user/project settings or hooks, no MCP servers, nothing saved.
        .args(["--tools", "", "--setting-sources", "", "--strict-mcp-config", "--disable-slash-commands"])
        .arg("--no-session-persistence");
    // Prompt on stdin, so a transcript starting with "-" can't be read as a flag.
    let out = tokio::time::timeout(TIMEOUT, crate::speech::output(cmd, Some(&prompt)))
        .await
        .map_err(|_| format!("claude: no answer within {} s", TIMEOUT.as_secs()))??;
    // On failure (e.g. signed out) the CLI exits non-zero with the reason in the JSON on stdout.
    let reply: Value = serde_json::from_slice(&out.stdout).map_err(|_| {
        format!("claude {}: {}", out.status, String::from_utf8_lossy(&out.stderr).trim())
    })?;
    let (answer, keep) = answer_text(&reply)?;
    if keep {
        convo.0.lock().await.remember(question, &answer);
    }
    Ok(answer)
}

// The answer, and whether it belongs in memory (a refusal becomes a spoken apology that is not kept).
fn answer_text(reply: &Value) -> Result<(String, bool), String> {
    if reply["is_error"] == true {
        return Err(format!("claude: {}", reply["result"].as_str().unwrap_or("error")));
    }
    match reply["stop_reason"].as_str() {
        Some("refusal") => return Ok(("Sorry, I can't help with that.".into(), false)),
        Some("max_tokens") => return Err("claude: answer cut off at max_tokens".into()),
        _ => {}
    }
    // History goes in as "User:/Assistant:" lines, so the model may echo the label back.
    let text = reply["result"].as_str().unwrap_or("").trim();
    let text = text.strip_prefix("Assistant:").unwrap_or(text).trim();
    if text.is_empty() {
        return Err(format!("claude: no text (stop_reason {})", reply["stop_reason"]));
    }
    Ok((text.into(), true))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn conversation_keeps_last_turns_in_order() {
        let mut c = Turns::default();
        assert_eq!(c.prompt("hi"), "hi");
        for i in 0..KEEP_TURNS + 2 {
            c.remember(&format!("q{i}"), &format!("a{i}"));
        }
        let p = c.prompt("now");
        assert!(p.starts_with("Conversation so far:\nUser: q2\nAssistant: a2\n"), "{p}");
        assert!(!p.contains("q1\n"));
        assert!(p.ends_with("Assistant: a7\n\nUser: now"), "{p}");
    }

    #[test]
    fn answer_text_keeps_only_real_answers() {
        let ok = json!({"is_error": false, "stop_reason": "end_turn", "result": " It is noon. "});
        assert_eq!(answer_text(&ok).unwrap(), ("It is noon.".into(), true));
        let echoed = json!({"is_error": false, "stop_reason": "end_turn", "result": "Assistant: It is noon."});
        assert_eq!(answer_text(&echoed).unwrap(), ("It is noon.".into(), true));
        let refusal = json!({"is_error": false, "stop_reason": "refusal", "result": ""});
        assert_eq!(answer_text(&refusal).unwrap(), ("Sorry, I can't help with that.".into(), false));
        assert!(answer_text(&json!({"is_error": true, "result": "Not logged in"})).is_err());
        assert!(answer_text(&json!({"is_error": false, "stop_reason": "end_turn", "result": ""})).is_err());
        assert!(answer_text(&json!({"is_error": false, "stop_reason": "max_tokens", "result": "It is"})).is_err());
    }
}
