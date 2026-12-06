// Hand-offs: a spoken request that would change something goes to the Jeeves bot through the Orca CLI,
// only after the owner says yes to its spoken summary. Watchman itself never makes the change.
use serde_json::Value;
use std::time::{Duration, Instant};
use tokio::process::Command;

pub const BOT: &str = "bot:Jeeves";
pub const CONFIRM_WINDOW: Duration = Duration::from_secs(60); // the watch records its yes/no right after the summary
const SEND_TIMEOUT: Duration = Duration::from_secs(20);
const SUBJECT_CHARS: usize = 80;

#[derive(Clone, Debug, PartialEq)]
pub struct Handoff {
    pub summary: String, // one sentence, spoken back for confirmation
    pub request: String, // the full request for Jeeves
}

/// A hand-off waiting for its spoken yes/no, with the words that asked for it.
pub struct Pending {
    pub handoff: Handoff,
    pub heard: String,
    pub until: Instant,
}

/// The LLM's hand-off reply, `{"handoff": {"summary": "...", "request": "..."}}`; None for an ordinary answer.
pub fn parse(answer: &str) -> Option<Handoff> {
    let t = answer.trim().trim_start_matches("```json").trim_start_matches("```").trim_end_matches("```").trim();
    let v: Value = serde_json::from_str(t).ok()?;
    let field = |k: &str| v["handoff"][k].as_str().map(str::trim).filter(|s| !s.is_empty()).map(String::from);
    Some(Handoff { summary: field("summary")?, request: field("request")? })
}

#[derive(Debug, PartialEq)]
pub enum Reply {
    Yes,
    No,
    Unclear, // silence, mumble or anything else: nothing is sent
}

/// The spoken answer to "shall I send that?". A "no" anywhere wins over a "yes" ("yes, no, wait").
pub fn reply(transcript: &str) -> Reply {
    let lower = transcript.to_lowercase();
    let words: Vec<&str> = lower.split(|c: char| !c.is_alphanumeric() && c != '\'').filter(|w| !w.is_empty()).collect();
    let any = |set: &[&str]| words.iter().any(|w| set.contains(w));
    if any(&["no", "nope", "don't", "dont", "cancel", "stop", "wait", "not"]) {
        Reply::No
    } else if any(&["yes", "yeah", "yep", "yup", "sure", "ok", "okay", "confirm", "confirmed", "send", "correct", "please"]) {
        Reply::Yes
    } else {
        Reply::Unclear
    }
}

/// The message to Jeeves: what was said, the confirmed wording, and how to report back to the watch.
pub fn body(h: &Handoff, heard: &str, notify_url: &str) -> String {
    format!(
        "Request from the owner's watch (Watchman), confirmed by voice.\n\n\
         Do this: {request}\n\n\
         They said: \"{heard}\"\n\
         They said yes to: \"{summary}\"\n\
         Do only what they confirmed. If it is unclear or would do more than that, don't guess: report back and ask.\n\n\
         When done (or if it failed), tell the watch in one or two short spoken sentences. It vibrates and reads the text aloud:\n\
         curl -sS -H \"Authorization: Bearer $WATCHMAN_NOTIFY_TOKEN\" -H 'Content-Type: application/json' \
         -d '{{\"text\":\"<result>\"}}' {notify_url}\n\
         (WATCHMAN_NOTIFY_TOKEN is the watchman server's notify token; see \"Hand-offs\" in the watchman README.)",
        request = h.request,
        summary = h.summary,
    )
}

/// The Orca CLI arguments for the hand-off; text goes in as arguments, never through a shell.
pub fn args(h: &Handoff, heard: &str, notify_url: &str) -> Vec<String> {
    let subject: String = format!("Watch: {}", h.summary).chars().take(SUBJECT_CHARS).collect();
    ["orchestration", "send", "--environment", "local", "--to", BOT, "--chat", "new", "--type", "handoff", "--subject"]
        .into_iter()
        .map(String::from)
        .chain([subject, "--body".into(), body(h, heard, notify_url)])
        .collect()
}

/// Runs `orca` (or the `orca` given, for tests) and waits for it to accept the hand-off.
pub async fn send(orca: &str, h: &Handoff, heard: &str, notify_url: &str) -> Result<(), String> {
    let run = Command::new(orca).args(args(h, heard, notify_url)).kill_on_drop(true).output();
    let out = tokio::time::timeout(SEND_TIMEOUT, run)
        .await
        .map_err(|_| format!("orca: no answer within {} s", SEND_TIMEOUT.as_secs()))?
        .map_err(|e| format!("orca: {e}"))?;
    if out.status.success() {
        Ok(())
    } else {
        Err(format!("orca: {} {}", out.status, String::from_utf8_lossy(&out.stderr).trim()))
    }
}

#[cfg(test)]
    // A fake orca that records its arguments, one per line.
pub fn fake_orca(dir: &std::path::Path, exit: i32) -> (String, std::path::PathBuf) {
    use std::os::unix::fs::PermissionsExt;
    std::fs::create_dir_all(dir).unwrap();
    let (bin, log) = (dir.join("orca"), dir.join("orca.args"));
    std::fs::write(&bin, format!("#!/bin/sh\nprintf '%s\\n' \"$@\" > '{}'\necho nope >&2\nexit {exit}\n", log.display())).unwrap();
    std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o700)).unwrap();
    (bin.to_string_lossy().into(), log)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn h() -> Handoff {
        Handoff { summary: "I'll comment \"looks good\" on pull request 12.".into(), request: "Comment \"looks good\" on MorganAskins/watchman#12.".into() }
    }

    #[test]
    fn parse_reads_only_handoff_replies() {
        let j = r#"{"handoff": {"summary": "I'll move BEE-279 to Done.", "request": "Move Linear issue BEE-279 to Done."}}"#;
        assert_eq!(parse(j).unwrap().summary, "I'll move BEE-279 to Done.");
        assert_eq!(parse(&format!("```json\n{j}\n```")).unwrap().request, "Move Linear issue BEE-279 to Done.");
        assert!(parse("BEE two seventy-nine is in review.").is_none());
        assert!(parse(r#"{"handoff": {"summary": "x"}}"#).is_none());
        assert!(parse(r#"{"handoff": {"summary": " ", "request": "y"}}"#).is_none());
    }

    #[test]
    fn reply_needs_a_clear_yes() {
        for y in ["Yes.", "yeah, send it", "Okay", "Yes please"] {
            assert_eq!(reply(y), Reply::Yes, "{y}");
        }
        for n in ["No.", "no thanks", "Don't.", "yes, no, wait", "Cancel that"] {
            assert_eq!(reply(n), Reply::No, "{n}");
        }
        for u in ["", "what?", "hmm", "Yesterday"] {
            assert_eq!(reply(u), Reply::Unclear, "{u}");
        }
    }

    #[test]
    fn args_build_the_jeeves_handoff() {
        let a = args(&h(), "comment looks good on PR 12", "http://127.0.0.1:8080/notify");
        let after = |flag: &str| &a[a.iter().position(|x| x == flag).unwrap() + 1];
        assert_eq!(&a[..2], ["orchestration", "send"]);
        assert_eq!(after("--to"), "bot:Jeeves");
        assert_eq!(after("--chat"), "new");
        assert_eq!(after("--type"), "handoff");
        assert_eq!(after("--environment"), "local");
        assert!(after("--subject").starts_with("Watch: I'll comment") && after("--subject").chars().count() <= SUBJECT_CHARS);
        let b = after("--body");
        assert!(b.contains("Do this: Comment \"looks good\" on MorganAskins/watchman#12."));
        assert!(b.contains("They said: \"comment looks good on PR 12\""));
        assert!(b.contains("They said yes to: \"I'll comment \"looks good\" on pull request 12.\""));
        assert!(b.contains("$WATCHMAN_NOTIFY_TOKEN") && b.contains("http://127.0.0.1:8080/notify"));
    }

    #[tokio::test]
    async fn send_runs_orca_with_args_and_reports_failure() {
        let dir = std::env::temp_dir().join(format!("watchman-orca-{}", std::process::id()));
        let (bin, log) = fake_orca(&dir, 0);
        send(&bin, &h(), "x", "http://u/notify").await.unwrap();
        assert!(std::fs::read_to_string(&log).unwrap().starts_with("orchestration\nsend\n"));
        let (bin, _) = fake_orca(&dir, 3);
        let e = send(&bin, &h(), "x", "http://u/notify").await.unwrap_err();
        assert!(e.contains("nope"), "{e}");
        assert!(send("/nonexistent/orca", &h(), "x", "u").await.is_err());
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
