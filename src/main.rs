use axum::{
    Router,
    body::Bytes,
    extract::DefaultBodyLimit,
    http::{HeaderMap, HeaderValue, StatusCode, header::CONTENT_TYPE},
    response::IntoResponse,
    routing::{get, post},
};
use std::time::{SystemTime, UNIX_EPOCH};

const TALK_LIMIT: usize = 2 * 1024 * 1024;

fn app() -> Router {
    Router::new()
        .route("/ping", get(|| async { "pong" }))
        // Over-limit bodies get 413 from the Bytes extractor.
        .route("/talk", post(talk).layer(DefaultBodyLimit::max(TALK_LIMIT)))
}

// Step 1 stub: save the clip, echo it back as the reply.
async fn talk(headers: HeaderMap, body: Bytes) -> impl IntoResponse {
    if body.is_empty() {
        return Err((StatusCode::BAD_REQUEST, "empty clip"));
    }
    let dir = std::env::var_os("WATCHMAN_DATA")
        .filter(|v| !v.is_empty())
        .map(Into::into)
        .unwrap_or_else(|| std::env::temp_dir().join("watchman"));
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    // shortcut: clips are never deleted; prune once real replies replace the echo.
    let path = dir.join(format!("clip-{nanos}"));
    let saved = async {
        tokio::fs::create_dir_all(&dir).await?;
        tokio::fs::write(&path, &body).await
    }
    .await;
    if let Err(e) = saved {
        eprintln!("talk: saving {} failed: {e}", path.display());
        return Err((StatusCode::INTERNAL_SERVER_ERROR, "could not save clip"));
    }
    let content_type = headers
        .get(CONTENT_TYPE)
        .cloned()
        .unwrap_or(HeaderValue::from_static("application/octet-stream"));
    println!("talk: saved {} ({} bytes, {:?})", path.display(), body.len(), content_type);
    Ok(([(CONTENT_TYPE, content_type)], body))
}

#[tokio::main]
async fn main() {
    let addr = std::env::var("WATCHMAN_ADDR").unwrap_or_else(|_| "0.0.0.0:8080".into());
    let listener = tokio::net::TcpListener::bind(&addr).await.expect("bind WATCHMAN_ADDR");
    println!("listening on {addr}");
    axum::serve(listener, app()).await.expect("server error");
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
    async fn talk_echoes_clip() {
        let res = app().oneshot(talk_req(b"clip".to_vec())).await.unwrap();
        assert_eq!(res.status(), 200);
        assert_eq!(res.headers()[CONTENT_TYPE], "audio/mp4");
        let body = axum::body::to_bytes(res.into_body(), usize::MAX).await.unwrap();
        assert_eq!(&body[..], b"clip");
    }

    #[tokio::test]
    async fn talk_rejects_empty_and_oversized() {
        let res = app().oneshot(talk_req(vec![])).await.unwrap();
        assert_eq!(res.status(), 400);
        let res = app().oneshot(talk_req(vec![0; TALK_LIMIT + 1])).await.unwrap();
        assert_eq!(res.status(), 413);
    }
}
