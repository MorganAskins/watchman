// FCM HTTP v1: data-only pushes to the watch. Nothing from the service-account file is ever logged or returned.
use serde_json::{Value, json};
use std::path::PathBuf;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::Mutex;

const SCOPE: &str = "https://www.googleapis.com/auth/firebase.messaging";

pub struct Fcm {
    sa_path: PathBuf,
    http: reqwest::Client,
    cache: Mutex<Option<(String, String, Instant)>>, // access token, project_id, refresh after
}

impl Fcm {
    pub fn new(sa_path: PathBuf) -> Self {
        let http = reqwest::Client::builder().timeout(Duration::from_secs(10)).build().expect("http client");
        Self { sa_path, http, cache: Mutex::default() }
    }

    /// High-priority data push {type, id}. Err is "<status> <errorCode>" or a step name, never content or keys.
    pub async fn send(&self, device: &str, kind: &str, id: &str) -> Result<(), String> {
        let (access, project) = self.access().await?;
        let body = json!({"message": {"token": device, "data": {"type": kind, "id": id},
            "android": {"priority": "HIGH", "ttl": "3600s"}}});
        let res = self
            .http
            .post(format!("https://fcm.googleapis.com/v1/projects/{project}/messages:send"))
            .bearer_auth(access)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("fcm: {e}"))?;
        let status = res.status();
        if status.is_success() {
            return Ok(());
        }
        if matches!(status.as_u16(), 401 | 403) {
            *self.cache.lock().await = None; // token revoked or rotated: mint a fresh one on the next send
        }
        let err: Value = res.json().await.unwrap_or_default();
        let code = err["error"]["details"]
            .as_array()
            .into_iter()
            .flatten()
            .find_map(|d| d["errorCode"].as_str())
            .unwrap_or("?")
            .to_string();
        Err(format!("fcm {status} {code}"))
    }

    // Cached OAuth token; the lock is held while refreshing, so concurrent sends mint one token.
    async fn access(&self) -> Result<(String, String), String> {
        let mut cache = self.cache.lock().await;
        if let Some((tok, project, until)) = &*cache
            && Instant::now() < *until
        {
            return Ok((tok.clone(), project.clone()));
        }
        let raw = tokio::fs::read(&self.sa_path).await.map_err(|e| format!("service account: {}", e.kind()))?;
        let sa: Value = serde_json::from_slice(&raw).map_err(|_| "service account: not JSON".to_string())?;
        let field = |k: &str| sa[k].as_str().ok_or_else(|| format!("service account: no {k}"));
        let (email, pem, project) = (field("client_email")?, field("private_key")?, field("project_id")?);
        let token_uri = sa["token_uri"].as_str().unwrap_or("https://oauth2.googleapis.com/token");
        let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
        let claims = json!({"iss": email, "scope": SCOPE, "aud": token_uri, "iat": now, "exp": now + 3600});
        let key = jsonwebtoken::EncodingKey::from_rsa_pem(pem.as_bytes())
            .map_err(|_| "service account: bad private_key".to_string())?;
        let jwt = jsonwebtoken::encode(&jsonwebtoken::Header::new(jsonwebtoken::Algorithm::RS256), &claims, &key)
            .map_err(|_| "service account: signing failed".to_string())?;
        let res = self
            .http
            .post(token_uri)
            .form(&[("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"), ("assertion", jwt.as_str())])
            .send()
            .await
            .map_err(|e| format!("oauth: {e}"))?;
        let status = res.status();
        let body: Value = res.json().await.unwrap_or_default();
        let Some(access) = body["access_token"].as_str() else {
            return Err(format!("oauth {status} {}", body["error"].as_str().unwrap_or("?")));
        };
        let ttl = body["expires_in"].as_u64().unwrap_or(3600).saturating_sub(60);
        *cache = Some((access.into(), project.into(), Instant::now() + Duration::from_secs(ttl)));
        Ok((access.into(), project.into()))
    }
}
