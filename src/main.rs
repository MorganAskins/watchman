mod claude;
mod speech;

use axum::{
    Router,
    body::Bytes,
    extract::{DefaultBodyLimit, State},
    http::{HeaderName, StatusCode, header::CONTENT_TYPE},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use std::os::unix::fs::PermissionsExt;
use tokio::io::AsyncWriteExt;

// 30 s of the watch's 32 kbps AAC is ~120 KB; anything far bigger is not a watch clip.
const TALK_LIMIT: usize = 512 * 1024;
const KEEP_CLIPS: usize = 50;

const ANSWER_HEADER_CHARS: usize = 500;

#[derive(Clone)]
struct AppState {
    convo: Arc<claude::Conversation>,
}

fn app() -> Router {
    app_with(Default::default())
}

fn app_with(convo: Arc<claude::Conversation>) -> Router {
    let state = AppState { convo };
    Router::new()
        .route("/ping", get(|| async { "pong" }))
        // Over-limit bodies get 413 from the Bytes extractor.
        .route("/talk", post(talk).layer(DefaultBodyLimit::max(TALK_LIMIT)))
        .with_state(state)
}

fn data_dir() -> PathBuf {
    std::env::var_os("WATCHMAN_DATA")
        .filter(|v| !v.is_empty())
        .map(Into::into)
        .unwrap_or_else(|| std::env::temp_dir().join("watchman"))
}

// Clip → speech-to-text → Claude → text-to-speech → WAV reply.
// Transcript and answer go back percent-encoded in X-Transcript / X-Answer, stage times in Server-Timing.
async fn talk(State(s): State<AppState>, body: Bytes) -> Response {
    if body.is_empty() {
        return (StatusCode::BAD_REQUEST, "empty clip").into_response();
    }
    let dir = data_dir();
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let clip = dir.join(format!("clip-{nanos}"));
    // Voice clips are private: owner-only directory and files.
    let saved = async {
        tokio::fs::create_dir_all(&dir).await?;
        // Also tightens a directory left from an older build; ffmpeg/Piper temp WAVs live here too.
        tokio::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o700)).await?;
        let mut f = tokio::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&clip).await?;
        f.write_all(&body).await
    }
    .await;
    if let Err(e) = saved {
        eprintln!("talk: saving {} failed: {e}", clip.display());
        return (StatusCode::INTERNAL_SERVER_ERROR, "could not save clip").into_response();
    }
    println!("talk: saved {} ({} bytes)", clip.display(), body.len());
    let tmp = TempFiles([dir.join(format!("clip-{nanos}.wav")), dir.join(format!("reply-{nanos}.wav"))]);
    tokio::task::spawn_blocking(move || prune(&dir, KEEP_CLIPS));
    answer(&s, &clip, &tmp.0[0], &tmp.0[1]).await
}

// Deleted on drop, so they go even when the client hangs up mid-request and the handler is dropped.
struct TempFiles([PathBuf; 2]);

impl Drop for TempFiles {
    fn drop(&mut self) {
        for path in &self.0 {
            let _ = std::fs::remove_file(path);
        }
    }
}

async fn answer(s: &AppState, clip: &Path, wav: &Path, reply: &Path) -> Response {
    let start = Instant::now();
    let mut times = Vec::new();
    let mut headers = Vec::new();
    let result = async {
        timed(&mut times, "convert", speech::to_wav(clip, wav)).await.map_err(|e| ("convert", e))?;
        let question = timed(&mut times, "stt", speech::transcribe(wav)).await.map_err(|e| ("stt", e))?;
        headers.push((HeaderName::from_static("x-transcript"), pct(&question)));
        let answer = if question.is_empty() {
            "Sorry, I didn't catch that.".to_string()
        } else {
            timed(&mut times, "llm", claude::ask(&s.convo, &question)).await.map_err(|e| ("llm", e))?
        };
        // Headers have size limits; the full answer is in the audio.
        headers.push((HeaderName::from_static("x-answer"), pct(&cap(&answer, ANSWER_HEADER_CHARS))));
        timed(&mut times, "tts", speech::synthesize(&answer, reply)).await.map_err(|e| ("tts", e))?;
        println!("talk: heard {question:?}, answering {answer:?}");
        tokio::fs::read(reply).await.map_err(|e| ("tts", e.to_string()))
    }
    .await;
    times.push(("total", start.elapsed()));
    let timing = times.iter().map(|(n, d)| format!("{n};dur={}", d.as_millis())).collect::<Vec<_>>().join(", ");
    println!("talk: {timing}");
    headers.push((HeaderName::from_static("server-timing"), timing));
    match result {
        Ok(audio) => {
            headers.push((CONTENT_TYPE, "audio/wav".into()));
            (headers_map(headers), audio).into_response()
        }
        Err((stage, e)) => {
            eprintln!("talk: {stage} failed: {e}");
            let status = if stage == "llm" { StatusCode::BAD_GATEWAY } else { StatusCode::INTERNAL_SERVER_ERROR };
            (status, headers_map(headers), format!("{stage} failed: {e}\n")).into_response()
        }
    }
}

fn headers_map(pairs: Vec<(HeaderName, String)>) -> axum::http::HeaderMap {
    // Values are ASCII: percent-encoded text or our own timing string.
    pairs.into_iter().filter_map(|(k, v)| Some((k, v.parse().ok()?))).collect()
}

async fn timed<T>(times: &mut Vec<(&'static str, Duration)>, stage: &'static str, f: impl Future<Output = T>) -> T {
    let t = Instant::now();
    let out = f.await;
    times.push((stage, t.elapsed()));
    out
}

// The first `max` characters, with "…" when cut.
fn cap(s: &str, max: usize) -> String {
    match s.char_indices().nth(max) {
        Some((i, _)) => format!("{}…", &s[..i]),
        None => s.into(),
    }
}

// Percent-encodes everything but RFC 3986 unreserved characters (UTF-8 safe, decodable with URLDecoder).
fn pct(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => (b as char).to_string(),
            _ => format!("%{b:02X}"),
        })
        .collect()
}

// Keeps the newest `keep` saved clips (clip-<nanos>), deletes the rest.
fn prune(dir: &Path, keep: usize) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    let mut clips: Vec<(u128, PathBuf)> = entries
        .flatten()
        .filter_map(|e| Some((e.file_name().to_str()?.strip_prefix("clip-")?.parse().ok()?, e.path())))
        .collect();
    clips.sort_unstable();
    for (_, path) in &clips[..clips.len().saturating_sub(keep)] {
        let _ = std::fs::remove_file(path);
    }
}

#[tokio::main]
async fn main() {
    let addr = std::env::var("WATCHMAN_ADDR").unwrap_or_else(|_| "0.0.0.0:8080".into());
    let listener = tokio::net::TcpListener::bind(&addr).await.expect("bind WATCHMAN_ADDR");
    println!("listening on {addr}");
    let convo: Arc<claude::Conversation> = Default::default();
    tokio::spawn(claude::warm(convo.clone())); // CLI and MCP start-up before the first question
    axum::serve(listener, app_with(convo)).await.expect("server error");
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{body::Body, http::{Request, header::CONTENT_TYPE}};
    use tower::ServiceExt;

    #[tokio::test]
    async fn ping_returns_pong() {
        let res = app()
            .oneshot(Request::get("/ping").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), 200);
        let body = axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap();
        assert_eq!(&body[..], b"pong");
    }

    fn talk_req(body: Vec<u8>) -> Request<Body> {
        Request::post("/talk").header(CONTENT_TYPE, "audio/mp4").body(Body::from(body)).unwrap()
    }

    #[tokio::test]
    async fn talk_rejects_empty_and_oversized() {
        let res = app().oneshot(talk_req(vec![])).await.unwrap();
        assert_eq!(res.status(), 400);
        let res = app().oneshot(talk_req(vec![0; TALK_LIMIT + 1])).await.unwrap();
        assert_eq!(res.status(), 413);
    }

    #[tokio::test]
    async fn talk_reports_failed_stage() {
        let res = app().oneshot(talk_req(b"not audio".to_vec())).await.unwrap();
        assert_eq!(res.status(), 500);
        assert!(res.headers()["server-timing"].to_str().unwrap().starts_with("convert;dur="));
        assert!(res.headers().get("x-transcript").is_none());
        let body = axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap();
        assert!(body.starts_with(b"convert failed: ffmpeg"), "{body:?}");
    }

    #[test]
    fn pct_encodes_all_but_unreserved() {
        assert_eq!(pct("It's 5°C, ok?"), "It%27s%205%C2%B0C%2C%20ok%3F");
        assert_eq!(pct("a-b_c.d~e"), "a-b_c.d~e");
    }

    #[test]
    fn cap_cuts_on_char_boundary() {
        assert_eq!(cap("héllo", 5), "héllo");
        assert_eq!(cap("héllo", 2), "hé…");
    }

    #[test]
    fn prune_keeps_newest_clips_only() {
        let dir = std::env::temp_dir().join(format!("watchman-prune-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        for name in ["clip-9", "clip-10", "clip-11", "clip-12.wav", "reply-1.wav"] {
            std::fs::write(dir.join(name), b"x").unwrap();
        }
        prune(&dir, 2);
        let mut left: Vec<_> = std::fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(left, ["clip-10", "clip-11", "clip-12.wav", "reply-1.wav"]);
    }
}
