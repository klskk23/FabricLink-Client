//! Client API (api/openapi.yaml): fetch the nodes of an enterprise.
//!
//! TLS is always verified against the system's trusted roots; there is no
//! way to skip verification.

use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::error::{AppError, Result};

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq)]
pub struct Node {
    pub id: String,
    pub name: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub config: String,
    pub updated_at: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Migration {
    pub base_url: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Profiles {
    #[allow(dead_code)] // part of the contract; not needed by the app yet
    pub enterprise: String,
    pub nodes: Vec<Node>,
    pub migration: Option<Migration>,
    /// Whether this enterprise asks clients to report usage.
    #[serde(default)]
    pub telemetry: bool,
}

#[derive(Deserialize)]
struct ErrorBody {
    error: ErrorDetail,
}

#[derive(Deserialize)]
struct ErrorDetail {
    code: String,
    message: String,
}

/// Builds the HTTP client. `extra_root` is for tests only.
pub fn client(extra_root: Option<reqwest::Certificate>) -> reqwest::Client {
    let mut b = reqwest::Client::builder()
        .https_only(true)
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(30))
        .user_agent(concat!("FabricLink/", env!("CARGO_PKG_VERSION")));
    if let Some(c) = extra_root {
        b = b.add_root_certificate(c);
    }
    b.build().expect("HTTP client")
}

/// Accepts only https:// base URLs and trims a trailing slash.
pub fn normalize_base(base: &str) -> Result<String> {
    let b = base.trim().trim_end_matches('/');
    match reqwest::Url::parse(b) {
        Ok(u) if u.scheme() == "https" && u.host_str().is_some() => Ok(b.to_string()),
        _ => Err(AppError::new("invalid_server", format!("not an https URL: {base}"))),
    }
}

/// POST {base}/client/v1/profiles.
pub async fn fetch_profiles(http: &reqwest::Client, base: &str, enterprise: &str) -> Result<Profiles> {
    let base = normalize_base(base)?;
    let resp = http
        .post(format!("{base}/client/v1/profiles"))
        .json(&serde_json::json!({ "enterprise": enterprise }))
        .send()
        .await
        .map_err(transport_error)?;
    let status = resp.status();
    let retry_after = resp
        .headers()
        .get(reqwest::header::RETRY_AFTER)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.trim().parse::<u64>().ok());
    let body = resp.bytes().await.map_err(transport_error)?;
    if status.is_success() {
        let mut p: Profiles = serde_json::from_slice(&body)
            .map_err(|e| AppError::new("invalid_response", format!("unexpected response: {e}")))?;
        // Clients ignore tunnel types they do not support.
        p.nodes.retain(|n| n.kind == "openvpn");
        if let Some(m) = &p.migration {
            if normalize_base(&m.base_url).is_err() {
                p.migration = None;
            }
        }
        return Ok(p);
    }
    let detail = serde_json::from_slice::<ErrorBody>(&body).ok().map(|b| b.error);
    let mut err = match (status.as_u16(), detail) {
        (404, Some(d)) if d.code == "enterprise_not_found" => AppError::new("enterprise_not_found", d.message),
        (429, d) => AppError::new(
            "source_blocked",
            d.map(|d| d.message).unwrap_or_else(|| "too many requests".into()),
        ),
        (_, Some(d)) => AppError::new("server_error", format!("{} {}: {}", status.as_u16(), d.code, d.message)),
        (_, None) => AppError::new("server_error", format!("HTTP {}", status.as_u16())),
    };
    err.retry_after = retry_after.filter(|_| status.as_u16() == 429);
    Err(err)
}

/// Fetches from `base`; when it cannot be reached at all (network error) and
/// a pre-migration address is known, tries that one instead.
pub async fn fetch_with_fallback(http: &reqwest::Client, base: &str, previous: Option<&str>, enterprise: &str) -> Result<Profiles> {
    let res = fetch_profiles(http, base, enterprise).await;
    match (&res, previous) {
        (Err(e), Some(prev)) if e.code.starts_with("network_") => fetch_profiles(http, prev, enterprise).await,
        _ => res,
    }
}

fn transport_error(e: reqwest::Error) -> AppError {
    // Walk the source chain: certificate problems surface from rustls.
    let mut chain = format!("{e}");
    let mut src = std::error::Error::source(&e);
    while let Some(s) = src {
        chain.push_str(": ");
        chain.push_str(&s.to_string());
        src = s.source();
    }
    let lower = chain.to_lowercase();
    if lower.contains("certificate") || lower.contains("unknownissuer") || lower.contains("invalid peer") {
        AppError::new("tls_untrusted", chain)
    } else if e.is_timeout() {
        AppError::new("network_timeout", chain)
    } else {
        AppError::new("network_unreachable", chain)
    }
}

#[cfg(test)]
pub mod tests_support {
    use std::sync::Arc;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    /// A one-shot HTTPS server on 127.0.0.1 answering every request with `reply`.
    /// Returns the base URL and the certificate (DER) it serves.
    pub async fn https_server(reply: impl Into<String>) -> (String, Vec<u8>) {
        let reply: std::sync::Arc<str> = reply.into().into();
        let _ = tokio_rustls::rustls::crypto::ring::default_provider().install_default();
        let ck = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
        let cert_der = ck.cert.der().to_vec();
        let key = tokio_rustls::rustls::pki_types::PrivateKeyDer::Pkcs8(ck.key_pair.serialize_der().into());
        let cfg = tokio_rustls::rustls::ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(vec![ck.cert.der().clone()], key)
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(cfg));
        let l = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = l.local_addr().unwrap().port();
        tokio::spawn(async move {
            loop {
                let Ok((tcp, _)) = l.accept().await else { return };
                let acceptor = acceptor.clone();
                let reply = reply.clone();
                tokio::spawn(async move {
                    let Ok(mut tls) = acceptor.accept(tcp).await else { return };
                    let mut buf = vec![0u8; 8192];
                    let _ = tls.read(&mut buf).await;
                    let _ = tls.write_all(reply.as_bytes()).await;
                    let _ = tls.shutdown().await;
                });
            }
        });
        (format!("https://localhost:{port}"), cert_der)
    }


    /// Serves `json` over HTTPS; returns its URL and a client trusting it.
    pub async fn serve(json: String) -> (String, reqwest::Client) {
        let reply = format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{json}");
        let (url, cert) = https_server(reply).await;
        (url, super::client(Some(reqwest::Certificate::from_der(&cert).unwrap())))
    }
}

#[cfg(test)]
mod tests {
    use super::tests_support::https_server;
    use super::*;

    fn trusting(cert: &[u8]) -> reqwest::Client {
        client(Some(reqwest::Certificate::from_der(cert).unwrap()))
    }

    const OK: &str = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n\
        {\"enterprise\":\"Acme0001\",\"nodes\":[\
        {\"id\":\"1b4e28ba-2fa1-11d2-883f-0016d3cca427\",\"name\":\"SG\",\"type\":\"openvpn\",\"config\":\"client\\n\",\"updated_at\":\"2026-12-01T00:00:00Z\"},\
        {\"id\":\"2b4e28ba-2fa1-11d2-883f-0016d3cca427\",\"name\":\"WG\",\"type\":\"wireguard\",\"config\":\"x\",\"updated_at\":\"2026-12-01T00:00:00Z\"}],\
        \"migration\":{\"base_url\":\"https://new.example.com\"}}";

    #[tokio::test]
    async fn fetches_nodes_and_migration() {
        let (base, cert) = https_server(OK).await;
        let p = fetch_profiles(&trusting(&cert), &base, "Acme0001").await.unwrap();
        assert_eq!(p.enterprise, "Acme0001");
        assert_eq!(p.nodes.len(), 1, "unsupported tunnel types are dropped");
        assert_eq!(p.nodes[0].name, "SG");
        assert_eq!(p.migration.unwrap().base_url, "https://new.example.com");
    }

    #[tokio::test]
    async fn untrusted_certificate_is_rejected() {
        let (base, _) = https_server(OK).await;
        let err = fetch_profiles(&client(None), &base, "Acme0001").await.unwrap_err();
        assert_eq!(err.code, "tls_untrusted", "{err}");
    }

    #[tokio::test]
    async fn maps_not_found_and_blocked() {
        let (base, cert) = https_server(
            "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n\
             {\"error\":{\"code\":\"enterprise_not_found\",\"message\":\"enterprise not found\"}}",
        )
        .await;
        let err = fetch_profiles(&trusting(&cert), &base, "Nope0000").await.unwrap_err();
        assert_eq!(err.code, "enterprise_not_found");

        let (base, cert) = https_server(
            "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 1800\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n\
             {\"error\":{\"code\":\"source_blocked\",\"message\":\"blocked\"}}",
        )
        .await;
        let err = fetch_profiles(&trusting(&cert), &base, "Nope0000").await.unwrap_err();
        assert_eq!((err.code.as_str(), err.retry_after), ("source_blocked", Some(1800)));
    }

    #[tokio::test]
    async fn falls_back_to_previous_address_only_when_unreachable() {
        let (base, cert) = https_server(OK).await;
        let http = trusting(&cert);
        let p = fetch_with_fallback(&http, "https://127.0.0.1:1", Some(&base), "Acme0001").await.unwrap();
        assert_eq!(p.nodes.len(), 1);
        // An answer from the new address (even an error) is final.
        let (nf, cert2) = https_server(
            "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n\
             {\"error\":{\"code\":\"enterprise_not_found\",\"message\":\"x\"}}",
        )
        .await;
        let http = client(Some(reqwest::Certificate::from_der(&cert2).unwrap()));
        let err = fetch_with_fallback(&http, &nf, Some("https://127.0.0.1:1"), "Acme0001").await.unwrap_err();
        assert_eq!(err.code, "enterprise_not_found");
    }

    #[tokio::test]
    async fn insecure_and_unreachable_servers() {
        assert_eq!(normalize_base("http://example.com").unwrap_err().code, "invalid_server");
        assert_eq!(normalize_base("https://example.com/").unwrap(), "https://example.com");
        let err = fetch_profiles(&client(None), "https://127.0.0.1:1", "x").await.unwrap_err();
        assert_eq!(err.code, "network_unreachable", "{err}");
    }

    /// Real request against a server given in FABRICLINK_TEST_SERVER (and
    /// FABRICLINK_TEST_ENTERPRISE); skipped otherwise. Optional:
    /// FABRICLINK_TEST_CA (PEM file of a test CA to trust) and
    /// FABRICLINK_TEST_MIGRATION (expected migration base_url).
    #[tokio::test]
    async fn live_server() {
        let (Ok(base), Ok(ent)) = (std::env::var("FABRICLINK_TEST_SERVER"), std::env::var("FABRICLINK_TEST_ENTERPRISE"))
        else {
            return;
        };
        let http = client(
            std::env::var("FABRICLINK_TEST_CA")
                .ok()
                .map(|p| reqwest::Certificate::from_pem(&std::fs::read(p).unwrap()).unwrap()),
        );
        let p = fetch_profiles(&http, &base, &ent).await.unwrap();
        assert!(!p.nodes.is_empty());
        assert!(p.nodes.iter().all(|n| n.config.contains("client") && n.id.len() == 36));
        match std::env::var("FABRICLINK_TEST_MIGRATION") {
            Ok(want) => assert_eq!(p.migration.map(|m| m.base_url).as_deref(), Some(want.as_str())),
            Err(_) => assert!(p.migration.is_none()),
        }
        let err = fetch_profiles(&http, &base, "FabricLinkNoSuchEnterprise0000").await.unwrap_err();
        assert_eq!(err.code, "enterprise_not_found");
    }
}
