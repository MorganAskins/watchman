// Claude via one long-lived Claude Code CLI process (`claude -p` in stream-json mode), signed in as
// the owner: no API key on the server. Its only tool is Linear, read-only (off in config: no tools); changes are
// handed off to Jeeves (see handoff.rs).
use crate::config::Config;
use serde_json::{Value, json};
use std::process::Stdio;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::sync::Mutex;

// Model is in config: haiku is the fastest alias (~1.9 s per call on the server vs ~3.3 s for sonnet).
const VOICE: &str = r#"You are a voice assistant on a smartwatch. Your reply is spoken aloud: one or two short sentences, plain words, no markdown, lists, links or emoji. Say numbers and issue IDs the way a person would: BEE-279 is "BEE two seventy-nine"."#;
const NO_TOOLS: &str = "You have no tools to look anything up. When asked for something you can't do, say so plainly in one sentence.";
// The hand-off "tool" is a reply format the server acts on (after a spoken yes), so the model can't make the change itself.
const HANDOFF: &str = r#"You never change anything yourself. When the owner asks for something that would change something (comment on a pull request, create or move a Linear issue, post or send a message, and so on), hand it off to Jeeves, the owner's assistant bot: reply with only this JSON and nothing else:
{"handoff": {"summary": "One short spoken sentence of exactly what will be done, starting with I'll, e.g. I'll move BEE two seventy-nine to Done.", "request": "The full request for Jeeves, with every detail needed: service, account or repo, issue or PR id, exact text to post."}}
Look up what you need first so the request is exact. Never hand off a question you can answer. The owner will be asked to confirm before anything is sent."#;
const LINEAR: &str = r#"You can look things up in Linear, read-only, and nothing else. When asked for something you can't do, say so plainly in one sentence.
Linear tool: mcp__wrappers__linear_gql_read with {"account": NAME, "args": [GRAPHQL_QUERY]} or {"account": NAME, "args": [QUERY, VARIABLES_JSON]}. Queries only, never a mutation. Errors come back in the "errors" array.
Accounts: "alvearics" (company-wide, team BEE) and "armada" (team ARM). Pick by issue prefix (BEE- is alvearics, ARM- is armada) or by team name. When it isn't clear which (for example "what's assigned to me"), query both and combine the answers.
Useful queries:
{ issue(id: "BEE-279") { identifier title state { name } assignee { name } priorityLabel dueDate } }
{ viewer { assignedIssues(first: 10, filter: {state: {type: {in: ["started", "unstarted"]}}}) { nodes { identifier title state { name } } } } }
query($q: String!) { searchIssues(term: $q, first: 5) { nodes { identifier title state { name } } } }"#;
const LINEAR_READ: &str = "mcp__wrappers__linear_gql_read";
// server.py exposes <svc>_read/_write for each of these and has no option to expose fewer.
const WRAPPER_SERVICES: [&str; 8] =
    ["github", "linear_gql", "slack_api", "jira_api", "notion_api", "discord_api", "gmail", "gcloud_sa"];
// Memory is the session's own: a turn sees every earlier turn in this process. To cap context (Linear
// JSON replies pile up) the process is replaced after config.memory_turns answers, which forgets everything.
const TIMEOUT: Duration = Duration::from_secs(30);

/// The Claude process and its conversation. One turn at a time: the lock is held for the whole turn.
#[derive(Default)]
pub struct Conversation(Mutex<Option<Session>>);

struct Session {
    child: Child, // kill_on_drop: dropping the Session kills the process
    stdin: ChildStdin,
    stdout: Lines<BufReader<ChildStdout>>,
    turns: usize,
    spawned: (String, bool), // (model, linear) it was started with; a config change replaces it
}

// The owner's `wrappers` MCP server (as `claude mcp get wrappers` shows), passed explicitly so user settings don't matter.
fn mcp_config() -> String {
    let server = format!("{}/.homefiles/mcp/server.py", std::env::var("HOME").unwrap_or_default());
    json!({"mcpServers": {"wrappers": {"type": "stdio", "command": "python3", "args": [server]}}}).to_string()
}

fn args(model: &str, linear: bool) -> Vec<String> {
    let system = format!("{VOICE}\n{}\n{HANDOFF}", if linear { LINEAR } else { NO_TOOLS });
    // No built-in tools, no user/project settings or hooks, only our MCP server (if any), nothing saved.
    let mut a: Vec<String> = ["-p", "--model", model, "--system-prompt", &system]
        .into_iter()
        .chain(["--input-format", "stream-json", "--output-format", "stream-json", "--verbose"])
        .chain(["--tools", "", "--setting-sources", "", "--disable-slash-commands", "--no-session-persistence"])
        // Anything not allowed is denied, never prompted for (a new wrapper tool would be listed but denied).
        .chain(["--strict-mcp-config", "--permission-mode", "dontAsk", "--permission-prompts", "none"])
        .map(Into::into)
        .collect();
    if !linear {
        return a; // strict and no --mcp-config: no MCP servers at all
    }
    let deny: Vec<String> = WRAPPER_SERVICES
        .iter()
        .flat_map(|s| [format!("mcp__wrappers__{s}_read"), format!("mcp__wrappers__{s}_write")])
        .filter(|t| t != LINEAR_READ)
        .collect();
    a.extend(["--allowedTools".into(), LINEAR_READ.into(), "--mcp-config".into(), mcp_config()]);
    a.extend(["--disallowedTools".into(), deny.join(",")]);
    a
}

impl Session {
    fn usable(&mut self, cfg: &Config) -> bool {
        self.spawned == (cfg.model.clone(), cfg.linear) && matches!(self.child.try_wait(), Ok(None))
    }
}

fn spawn(cfg: &Config) -> Result<Session, String> {
    let mut child = Command::new("claude")
        .args(args(&cfg.model, cfg.linear))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit()) // into the server log
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| format!("claude: {e}"))?;
    let stdin = child.stdin.take().expect("stdin piped");
    let stdout = BufReader::new(child.stdout.take().expect("stdout piped")).lines();
    Ok(Session { child, stdin, stdout, turns: 0, spawned: (cfg.model.clone(), cfg.linear) })
}

/// Starts the process ahead of the first question (a failure is retried on that question).
pub async fn warm(convo: std::sync::Arc<Conversation>, cfg: Config) {
    let mut slot = convo.0.lock().await;
    if slot.is_none() {
        *slot = spawn(&cfg).inspect_err(|e| eprintln!("talk: starting {e}")).ok();
    }
}

/// Asks Claude and returns the spoken answer. The 30 s include waiting for an earlier turn to finish.
pub async fn ask(convo: &Conversation, question: &str, cfg: &Config) -> Result<String, String> {
    tokio::time::timeout(TIMEOUT, ask_now(convo, question, cfg))
        .await
        .map_err(|_| format!("claude: no answer within {} s", TIMEOUT.as_secs()))?
}

async fn ask_now(convo: &Conversation, question: &str, cfg: &Config) -> Result<String, String> {
    let mut slot = convo.0.lock().await;
    // Taken out for the turn: if the turn fails, times out or this request is dropped mid-turn, the
    // session is dropped with it (killing the process), so a stuck or half-read turn can't reach the next one.
    // Respawn on first use, when the process died since the last turn, or when model or tools changed.
    let mut session = match slot.take().map(|mut s| (s.usable(cfg), s)) {
        Some((true, s)) => s,
        _ => spawn(cfg)?,
    };
    let reply = turn(&mut session, question).await?;
    let (answer, keep) = answer_text(&reply)?;
    session.turns += 1;
    // A refusal is not kept: it would stay in the session, so start over. Respawning now warms the new
    // process (CLI and MCP start-up) while this answer is spoken.
    *slot = if keep && session.turns < cfg.memory_turns {
        Some(session)
    } else {
        spawn(cfg).inspect_err(|e| eprintln!("talk: respawning {e}")).ok() // retried on the next question
    };
    Ok(answer)
}

// Sends one user message and reads events up to its `result`.
async fn turn(s: &mut Session, question: &str) -> Result<Value, String> {
    let msg = json!({"type": "user", "message": {"role": "user", "content": question}});
    s.stdin.write_all(format!("{msg}\n").as_bytes()).await.map_err(|e| format!("claude stdin: {e}"))?;
    s.stdin.flush().await.map_err(|e| format!("claude stdin: {e}"))?;
    while let Some(line) = s.stdout.next_line().await.map_err(|e| format!("claude stdout: {e}"))? {
        if let Some(result) = result_event(&line) {
            return Ok(result);
        }
    }
    Err("claude exited without an answer (signed out? see server log)".into())
}

// The `result` event that ends a turn; other events (init, assistant, tool use) are skipped.
fn result_event(line: &str) -> Option<Value> {
    serde_json::from_str::<Value>(line).ok().filter(|v| v["type"] == "result")
}

// The answer, and whether it may stay in memory (a refusal becomes a spoken apology that is not kept).
fn answer_text(reply: &Value) -> Result<(String, bool), String> {
    if reply["is_error"] == true {
        return Err(format!("claude: {}", reply["result"].as_str().unwrap_or("error")));
    }
    match reply["stop_reason"].as_str() {
        Some("refusal") => return Ok(("Sorry, I can't help with that.".into(), false)),
        Some("max_tokens") => return Err("claude: answer cut off at max_tokens".into()),
        _ => {}
    }
    // Kept from the old "User:/Assistant:" history prompt; harmless if the model never echoes the label.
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

    #[test]
    fn result_event_ends_turn_with_answer() {
        assert!(result_event(r#"{"type":"system","subtype":"init","tools":[]}"#).is_none());
        assert!(result_event(r#"{"type":"assistant","message":{"content":[]}}"#).is_none());
        assert!(result_event("not json").is_none());
        let r = result_event(r#"{"type":"result","subtype":"success","is_error":false,"stop_reason":"end_turn","result":"BEE two seventy-nine is in review."}"#).unwrap();
        assert_eq!(answer_text(&r).unwrap(), ("BEE two seventy-nine is in review.".into(), true));
    }

    #[test]
    fn args_allow_only_linear_read() {
        let a = args("haiku", true);
        let after = |flag: &str| &a[a.iter().position(|x| x == flag).unwrap() + 1];
        assert_eq!(after("--tools"), "");
        assert_eq!(after("--allowedTools"), LINEAR_READ);
        assert_eq!(after("--permission-mode"), "dontAsk");
        assert!(a.contains(&"--strict-mcp-config".into()));
        let mcp: Value = serde_json::from_str(after("--mcp-config")).unwrap();
        assert_eq!(mcp["mcpServers"].as_object().unwrap().len(), 1);
        assert!(mcp["mcpServers"]["wrappers"]["args"][0].as_str().unwrap().ends_with("/.homefiles/mcp/server.py"));
        let deny: Vec<&str> = after("--disallowedTools").split(',').collect();
        assert_eq!(deny.len(), 15);
        assert!(deny.contains(&"mcp__wrappers__linear_gql_write") && !deny.contains(&LINEAR_READ));
        assert!(after("--system-prompt").contains("Linear tool:"));
    }

    #[test]
    fn args_without_linear_have_no_tools() {
        let a = args("sonnet", false);
        let after = |flag: &str| &a[a.iter().position(|x| x == flag).unwrap() + 1];
        assert_eq!(after("--model"), "sonnet");
        assert_eq!(after("--tools"), "");
        assert!(a.contains(&"--strict-mcp-config".into()));
        assert!(!a.iter().any(|x| x == "--mcp-config" || x == "--allowedTools"));
        let sys = after("--system-prompt");
        assert!(sys.contains("You have no tools") && !sys.contains("Linear tool") && sys.contains(r#"{"handoff""#));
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

#[cfg(test)]
mod live {
    use super::*;

    // Real CLI + wrappers server; run with `cargo test live_linear -- --ignored --nocapture`.
    #[tokio::test]
    #[ignore]
    async fn live_linear() {
        let (c, cfg) = (Conversation::default(), Config::default());
        for q in ["What is the capital of Sweden?", "What's the status of BEE-279?", "And who is it assigned to?", "What's assigned to me in Linear?", "Close BEE-279."] {
            let t = std::time::Instant::now();
            println!("{q} -> {:?} ({:?})", ask(&c, q, &cfg).await, t.elapsed());
        }
    }
}
