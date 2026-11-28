mod claude;
mod fcm;
mod speech;

use axum::{
    Router,
    body::Bytes,
    extract::{DefaultBodyLimit, Path as UrlPath, State},
    http::{HeaderMap, HeaderName, StatusCode, header::{AUTHORIZATION, CONTENT_TYPE}},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use serde_json::{Value, json};
use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use std::os::unix::fs::PermissionsExt;
use tokio::io::AsyncWriteExt;

// 30 s of the watch's 32 kbps AAC is ~120 KB; anything far bigger is not a watch clip.
const TALK_LIMIT: usize = 512 * 1024;
const KEEP_CLIPS: usize = 50;

const ANSWER_HEADER_CHARS: usize = 500;

const JSON_LIMIT: usize = 16 * 1024;
const NOTIFY_TEXT_CHARS: usize = 1000; // about a minute of Piper speech
const KEEP_MESSAGES: usize = 50;
const TOKEN_MAX: usize = 1024; // FCM tokens are ~150-200 chars
const FCM_TOKEN_FILE: &str = "fcm-token";

#[derive(Clone)]
struct AppState {
    convo: Arc<claude::Conversation>,
    dir: PathBuf,
    notify_token: Option<Arc<str>>,                              // WATCHMAN_NOTIFY_TOKEN
    fcm: Option<Arc<fcm::Fcm>>,                                  // None: WATCHMAN_FCM_SA unset
    messages: Arc<std::sync::Mutex<VecDeque<(String, Message)>>>, // (id, message), newest last
}

// Text and its WAV, synthesized once: by the warm-up after the push, or by the first fetch.
type Message = (String, Arc<tokio::sync::OnceCell<Bytes>>);

fn app() -> Router {
    app_with(state(Default::default()))
}

// Reads the environment once, so tests build AppState directly instead of racing on set_var.
fn state(convo: Arc<claude::Conversation>) -> AppState {
    AppState {
        convo,
        dir: data_dir(),
        notify_token: std::env::var("WATCHMAN_NOTIFY_TOKEN").ok().filter(|t| !t.is_empty()).map(Into::into),
        fcm: std::env::var_os("WATCHMAN_FCM_SA").filter(|v| !v.is_empty()).map(|p| Arc::new(fcm::Fcm::new(p.into()))),
        messages: Default::default(),
    }
}

fn app_with(state: AppState) -> Router {
    Router::new()
        .route("/ping", get(|| async { "pong" }))
        // Over-limit bodies get 413 from the Bytes extractor.
        .route("/talk", post(talk).layer(DefaultBodyLimit::max(TALK_LIMIT)))
        .route("/device", post(device).layer(DefaultBodyLimit::max(JSON_LIMIT)))
        .route("/notify", post(notify).layer(DefaultBodyLimit::max(JSON_LIMIT)))
        .route("/message/{id}", get(message))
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
    let dir = s.dir.clone();
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let clip = dir.join(format!("clip-{nanos}"));
    // Voice clips are private: owner-only directory and files.
    let saved = async {
        // ffmpeg/Piper temp WAVs live here too.
        private_dir(&dir).await?;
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
struct TempFiles<const N: usize>([PathBuf; N]);

impl<const N: usize> Drop for TempFiles<N> {
    fn drop(&mut self) {
        for path in &self.0 {
            let _ = std::fs::remove_file(path);
        }
    }
}

// Owner-only data directory; also tightens one left from an older build.
async fn private_dir(dir: &Path) -> std::io::Result<()> {
    tokio::fs::create_dir_all(dir).await?;
    tokio::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o700)).await
}

fn valid_token(t: &str) -> bool {
    !t.is_empty() && t.len() <= TOKEN_MAX && t.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_:.".contains(&b))
}

// Written beside, then renamed over: /notify never reads a half-written token.
async fn save_token(dir: &Path, token: &str) -> std::io::Result<()> {
    private_dir(dir).await?;
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let tmp = dir.join(format!("{FCM_TOKEN_FILE}.{nanos}"));
    let mut f = tokio::fs::OpenOptions::new().write(true).create_new(true).mode(0o600).open(&tmp).await?;
    f.write_all(token.as_bytes()).await?;
    f.flush().await?; // tokio writes in the background; finish before the rename
    tokio::fs::rename(&tmp, dir.join(FCM_TOKEN_FILE)).await
}

// The watch's push token. No auth yet: the tailnet is the lock (bearer tokens: TODO step 5).
async fn device(State(s): State<AppState>, body: Bytes) -> Response {
    let v: Value = serde_json::from_slice(&body).unwrap_or_default();
    let Some(token) = v["token"].as_str().filter(|t| valid_token(t)) else {
        return (StatusCode::BAD_REQUEST, "bad token").into_response();
    };
    if let Err(e) = save_token(&s.dir, token).await {
        eprintln!("device: saving token failed: {e}");
        return (StatusCode::INTERNAL_SERVER_ERROR, "could not save token").into_response();
    }
    println!("device: push token registered");
    StatusCode::NO_CONTENT.into_response()
}

// 128 random bits, hex: the id is the only lock on a message.
fn new_id() -> std::io::Result<String> {
    let mut b = [0u8; 16];
    std::io::Read::read_exact(&mut std::fs::File::open("/dev/urandom")?, &mut b)?;
    Ok(b.iter().map(|x| format!("{x:02x}")).collect())
}

// shortcut: in memory, lost on restart; a file store if messages must survive restarts.
// shortcut: up to 50 cached WAVs (~2.6 MB per 1000-char message at 22 kHz); lower KEEP_MESSAGES if memory bites.
fn remember(s: &AppState, id: &str, text: &str) -> Arc<tokio::sync::OnceCell<Bytes>> {
    let wav = Arc::<tokio::sync::OnceCell<Bytes>>::default();
    let mut m = s.messages.lock().unwrap();
    m.push_back((id.into(), (text.into(), wav.clone())));
    if m.len() > KEEP_MESSAGES {
        m.pop_front();
    }
    wav
}

fn recall(s: &AppState, id: &str) -> Option<Message> {
    s.messages.lock().unwrap().iter().find(|(i, _)| i == id).map(|(_, m)| m.clone())
}

fn forget(s: &AppState, id: &str) {
    s.messages.lock().unwrap().retain(|(i, _)| i != id);
}

fn authorized(s: &AppState, headers: &HeaderMap) -> bool {
    let Some(want) = &s.notify_token else { return false };
    let got = headers.get(AUTHORIZATION).and_then(|v| v.to_str().ok()).and_then(|v| v.strip_prefix("Bearer "));
    // Constant-time compare (length may leak).
    got.is_some_and(|g| g.len() == want.len() && g.bytes().zip(want.bytes()).fold(0, |a, (x, y)| a | (x ^ y)) == 0)
}

// A service's message: stored here under a fresh id; the push carries only {type, id}, never text.
async fn notify(State(s): State<AppState>, headers: HeaderMap, body: Bytes) -> Response {
    if !authorized(&s, &headers) {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    let v: Value = serde_json::from_slice(&body).unwrap_or_default();
    let Some(text) = v["text"].as_str().map(str::trim).filter(|t| !t.is_empty() && t.chars().count() <= NOTIFY_TEXT_CHARS)
    else {
        return (StatusCode::BAD_REQUEST, format!("text must be 1-{NOTIFY_TEXT_CHARS} characters")).into_response();
    };
    let Some(fcm) = &s.fcm else {
        return (StatusCode::SERVICE_UNAVAILABLE, "push not configured (WATCHMAN_FCM_SA)").into_response();
    };
    let device = match tokio::fs::read_to_string(s.dir.join(FCM_TOKEN_FILE)).await {
        Ok(d) => d,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => String::new(),
        Err(e) => {
            eprintln!("notify: reading device token failed: {}", e.kind());
            return (StatusCode::INTERNAL_SERVER_ERROR, "could not read device token").into_response();
        }
    };
    if device.trim().is_empty() {
        return (StatusCode::CONFLICT, "no device registered").into_response();
    }
    let Ok(id) = new_id() else { return (StatusCode::INTERNAL_SERVER_ERROR, "no id").into_response() };
    let wav = remember(&s, &id, text); // before the push: the watch may fetch as soon as it arrives
    if let Err(e) = fcm.send(device.trim(), "message", &id).await {
        forget(&s, &id); // failed pushes must not fill the store; the caller's retry stores it afresh
        eprintln!("notify: push failed: {e}");
        return (StatusCode::BAD_GATEWAY, format!("push failed: {e}\n")).into_response();
    }
    println!("notify: pushed a message ({} chars)", text.chars().count());
    // Piper runs now, so the tap plays at once; a fetch meanwhile waits for this same run.
    let (dir, text) = (s.dir.clone(), text.to_string());
    tokio::spawn(async move {
        if let Err(e) = wav.get_or_try_init(|| speak(&dir, &text)).await {
            eprintln!("notify: tts warm-up failed: {e}");
        }
    });
    axum::Json(json!({"id": id})).into_response()
}

// The id is the capability. Kept until pruned (last 50), so a failed fetch can be retried; the WAV is made once.
async fn message(State(s): State<AppState>, UrlPath(id): UrlPath<String>) -> Response {
    let Some((text, wav)) = recall(&s, &id) else { return (StatusCode::NOT_FOUND, "no such message").into_response() };
    let audio = wav.get_or_try_init(|| speak(&s.dir, &text)).await;
    let mut headers = vec![(HeaderName::from_static("x-text"), pct(&cap(&text, ANSWER_HEADER_CHARS)))];
    match audio {
        Ok(audio) => {
            headers.push((CONTENT_TYPE, "audio/wav".into()));
            (headers_map(headers), audio.clone()).into_response()
        }
        Err(e) => {
            eprintln!("message: tts failed: {e}");
            (StatusCode::INTERNAL_SERVER_ERROR, headers_map(headers), format!("tts failed: {e}\n")).into_response()
        }
    }
}

// Piper → WAV bytes, through a temp file deleted on drop.
async fn speak(dir: &Path, text: &str) -> Result<Bytes, String> {
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let tmp = TempFiles([dir.join(format!("message-{nanos}.wav"))]);
    private_dir(dir).await.map_err(|e| e.to_string())?;
    speech::synthesize(text, &tmp.0[0]).await?;
    tokio::fs::read(&tmp.0[0]).await.map(Bytes::from).map_err(|e| e.to_string())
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
    axum::serve(listener, app_with(state(convo))).await.expect("server error");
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

    fn test_state(name: &str, notify: Option<&str>, fcm: bool) -> AppState {
        let dir = std::env::temp_dir().join(format!("watchman-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        AppState {
            convo: Default::default(),
            dir,
            notify_token: notify.map(Into::into),
            fcm: fcm.then(|| Arc::new(fcm::Fcm::new("/nonexistent".into()))),
            messages: Default::default(),
        }
    }

    async fn send(s: &AppState, req: Request<Body>) -> (StatusCode, axum::http::HeaderMap, String) {
        let res = app_with(s.clone()).oneshot(req).await.unwrap();
        let (status, headers) = (res.status(), res.headers().clone());
        let body = axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap();
        (status, headers, String::from_utf8_lossy(&body).into_owned())
    }

    fn json_req(path: &str, auth: Option<&str>, body: &str) -> Request<Body> {
        let mut r = Request::post(path).header(CONTENT_TYPE, "application/json");
        if let Some(a) = auth {
            r = r.header(AUTHORIZATION, a);
        }
        r.body(Body::from(body.to_string())).unwrap()
    }

    #[tokio::test]
    async fn save_token_is_owner_only() {
        let s = test_state("token", None, false);
        save_token(&s.dir, "first").await.unwrap();
        save_token(&s.dir, "second").await.unwrap();
        let path = s.dir.join(FCM_TOKEN_FILE);
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "second");
        assert_eq!(std::fs::metadata(&path).unwrap().permissions().mode() & 0o777, 0o600);
        assert_eq!(std::fs::metadata(&s.dir).unwrap().permissions().mode() & 0o777, 0o700);
        let names: Vec<_> = std::fs::read_dir(&s.dir).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        std::fs::remove_dir_all(&s.dir).unwrap();
        assert_eq!(names, [FCM_TOKEN_FILE]);
    }

    #[tokio::test]
    async fn device_validates_token() {
        let s = test_state("device", None, false);
        let long = format!(r#"{{"token":"{}"}}"#, "x".repeat(TOKEN_MAX + 1));
        for body in ["", "{}", r#"{"token":""}"#, r#"{"token":5}"#, r#"{"token":"a b"}"#, &long] {
            assert_eq!(send(&s, json_req("/device", None, body)).await.0, 400, "{body}");
        }
        assert_eq!(send(&s, json_req("/device", None, r#"{"token":"abc:DE-F_1.2"}"#)).await.0, 204);
        assert_eq!(std::fs::read_to_string(s.dir.join(FCM_TOKEN_FILE)).unwrap(), "abc:DE-F_1.2");
        std::fs::remove_dir_all(&s.dir).unwrap();
    }

    #[tokio::test]
    async fn notify_requires_bearer() {
        let s = test_state("bearer-none", None, false);
        assert_eq!(send(&s, json_req("/notify", Some("Bearer x"), r#"{"text":"hi"}"#)).await.0, 401);
        let s = test_state("bearer", Some("s3cret"), false);
        for auth in [None, Some("Bearer wrong"), Some("Bearer s3cre"), Some("s3cret")] {
            assert_eq!(send(&s, json_req("/notify", auth, r#"{"text":"hi"}"#)).await.0, 401, "{auth:?}");
        }
        assert_eq!(send(&s, json_req("/notify", Some("Bearer s3cret"), "{}")).await.0, 400);
        assert_eq!(send(&s, json_req("/notify", Some("Bearer s3cret"), r#"{"text":"hi"}"#)).await.0, 503);
    }

    #[tokio::test]
    async fn notify_without_device_is_409_and_failed_push_is_502() {
        let s = test_state("notify", Some("s3cret"), true);
        let req = || json_req("/notify", Some("Bearer s3cret"), r#"{"text":"secret words"}"#);
        assert_eq!(send(&s, req()).await.0, 409);
        save_token(&s.dir, "tok").await.unwrap();
        let (status, _, body) = send(&s, req()).await;
        std::fs::remove_dir_all(&s.dir).unwrap();
        assert_eq!(status, 502);
        assert!(body.contains("service account"), "{body}");
        assert!(!body.contains("secret words"), "{body}");
        assert!(s.messages.lock().unwrap().is_empty(), "failed push must forget the message");
    }

    #[test]
    fn messages_are_bounded() {
        let s = test_state("bounded", None, false);
        for i in 0..=KEEP_MESSAGES {
            remember(&s, &i.to_string(), "t");
        }
        assert!(recall(&s, "0").is_none());
        assert_eq!(recall(&s, &KEEP_MESSAGES.to_string()).map(|m| m.0).as_deref(), Some("t"));
        assert!(recall(&s, "nope").is_none());
    }

    #[tokio::test]
    async fn notify_token_read_error_is_500() {
        let s = test_state("token-dir", Some("s3cret"), true);
        std::fs::create_dir_all(s.dir.join(FCM_TOKEN_FILE)).unwrap(); // a directory: read fails, not NotFound
        let (status, _, body) = send(&s, json_req("/notify", Some("Bearer s3cret"), r#"{"text":"hi"}"#)).await;
        std::fs::remove_dir_all(&s.dir).unwrap();
        assert_eq!(status, 500);
        assert!(!body.contains(s.dir.to_str().unwrap()), "{body}");
    }

    #[tokio::test]
    async fn message_serves_cached_wav() {
        let s = test_state("cached", None, false);
        let id = new_id().unwrap();
        remember(&s, &id, "hi").set(Bytes::from_static(b"RIFF")).unwrap();
        let (status, headers, body) = send(&s, Request::get(format!("/message/{id}")).body(Body::empty()).unwrap()).await;
        assert_eq!(status, 200);
        assert_eq!(headers[CONTENT_TYPE], "audio/wav");
        assert_eq!(headers["x-text"], "hi");
        assert_eq!(body, "RIFF");
    }

    #[tokio::test]
    async fn message_unknown_id_is_404() {
        let s = test_state("unknown", None, false);
        let req = Request::get("/message/0123456789abcdef0123456789abcdef").body(Body::empty()).unwrap();
        assert_eq!(send(&s, req).await.0, 404);
    }

    #[tokio::test]
    async fn message_sends_text_header() {
        let s = test_state("message", None, false);
        let id = new_id().unwrap();
        remember(&s, &id, "It's 5°C");
        let (_, headers, _) = send(&s, Request::get(format!("/message/{id}")).body(Body::empty()).unwrap()).await;
        assert_eq!(headers["x-text"], pct("It's 5°C").as_str());
        let left = std::fs::read_dir(&s.dir).unwrap().flatten().any(|e| e.file_name().to_string_lossy().starts_with("message-"));
        std::fs::remove_dir_all(&s.dir).unwrap();
        assert!(!left);
    }

    #[test]
    fn new_id_is_random_hex() {
        let (a, b) = (new_id().unwrap(), new_id().unwrap());
        assert_eq!(a.len(), 32);
        assert!(a.bytes().all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)));
        assert_ne!(a, b);
    }
}
