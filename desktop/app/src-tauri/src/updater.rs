//! Self-update. A manifest in Tauri's `latest.json` format lists the newest
//! version per platform; the installer is downloaded, its minisign signature
//! (made with `tauri signer sign`) checked against the public key built into
//! the app, and then handed to the system: Windows runs the NSIS installer in
//! update mode (UAC prompt; the installer stops, replaces and restarts the
//! service), macOS opens the pkg in Installer (administrator password; the
//! service lives outside the app bundle, so a bundle swap would not do).

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::error::{AppError, Result};

/// Manifest address, set at build time; without it updates are off.
pub const UPDATE_URL: Option<&str> = match option_env!("FABRICLINK_UPDATE_URL") {
    Some(s) if !s.is_empty() => Some(s),
    _ => None,
};

/// Base64 of the minisign public key file (`tauri signer generate`).
const PUBLIC_KEY: &str = include_str!("../updater.pub");

/// Largest installer accepted.
const MAX_SIZE: u64 = 512 << 20;

#[derive(Deserialize)]
struct Manifest {
    version: String,
    notes: Option<String>,
    pub_date: Option<String>,
    platforms: HashMap<String, PlatformEntry>,
}

#[derive(Deserialize)]
struct PlatformEntry {
    url: String,
    signature: String,
}

/// An update newer than the running version.
#[derive(Debug, Clone, Serialize)]
pub struct Available {
    pub version: String,
    pub notes: Option<String>,
    pub pub_date: Option<String>,
    #[serde(skip)]
    pub url: String,
    #[serde(skip)]
    pub signature: String,
}

/// Manifest key of this build.
pub fn platform_key() -> &'static str {
    if cfg!(windows) {
        "windows-x86_64"
    } else if cfg!(target_os = "macos") {
        "darwin-universal"
    } else {
        "linux-x86_64"
    }
}

fn parse_version(v: &str) -> Option<Vec<u64>> {
    let core = v.trim().trim_start_matches('v').split(['-', '+']).next()?;
    core.split('.').map(|p| p.parse().ok()).collect()
}

/// True when `candidate` is a newer release than `current` (pre-release and
/// build suffixes are ignored; malformed versions never update).
pub fn is_newer(candidate: &str, current: &str) -> bool {
    match (parse_version(candidate), parse_version(current)) {
        (Some(a), Some(b)) => a > b,
        _ => false,
    }
}

/// Fetches the manifest and returns the update for this platform, if newer.
pub async fn check(http: &reqwest::Client, url: &str, current: &str) -> Result<Option<Available>> {
    let url = crate::api::normalize_base(url)?;
    let resp = http.get(&url).send().await.map_err(net_error)?;
    if !resp.status().is_success() {
        return Err(AppError::new("update_unavailable", format!("update manifest: HTTP {}", resp.status().as_u16())));
    }
    let m: Manifest = resp
        .json()
        .await
        .map_err(|e| AppError::new("update_invalid", format!("update manifest: {e}")))?;
    if !is_newer(&m.version, current) {
        return Ok(None);
    }
    let Some(entry) = m.platforms.get(platform_key()) else {
        return Ok(None);
    };
    if crate::api::normalize_base(&entry.url).is_err() {
        return Err(AppError::new("update_invalid", "the update is not served over https"));
    }
    Ok(Some(Available {
        version: m.version,
        notes: m.notes,
        pub_date: m.pub_date,
        url: entry.url.clone(),
        signature: entry.signature.clone(),
    }))
}

fn decode_b64_text(s: &str) -> Result<String> {
    use base64::Engine;
    let b = base64::engine::general_purpose::STANDARD
        .decode(s.trim())
        .map_err(|e| AppError::new("update_signature", format!("not base64: {e}")))?;
    String::from_utf8(b).map_err(|e| AppError::new("update_signature", e.to_string()))
}

/// Checks a `tauri signer` signature (base64 of a minisign signature file)
/// against a public key (base64 of a minisign public key file).
pub fn verify_with(public_key_b64: &str, data: &[u8], signature_b64: &str) -> Result<()> {
    let pk = minisign_verify::PublicKey::decode(&decode_b64_text(public_key_b64)?)
        .map_err(|e| AppError::new("update_signature", format!("public key: {e}")))?;
    let sig = minisign_verify::Signature::decode(&decode_b64_text(signature_b64)?)
        .map_err(|e| AppError::new("update_signature", format!("signature: {e}")))?;
    pk.verify(data, &sig, true)
        .map_err(|_| AppError::new("update_signature", "the update's signature is not valid"))
}

pub fn verify(data: &[u8], signature_b64: &str) -> Result<()> {
    verify_with(PUBLIC_KEY, data, signature_b64)
}

/// Downloads the installer into `dir` and verifies it; reports progress as
/// (received, total) bytes.
pub async fn download(http: &reqwest::Client, a: &Available, dir: &Path, progress: impl Fn(u64, Option<u64>)) -> Result<PathBuf> {
    let mut resp = http
        .get(&a.url)
        .timeout(Duration::from_secs(30 * 60))
        .send()
        .await
        .map_err(net_error)?;
    if !resp.status().is_success() {
        return Err(AppError::new("update_unavailable", format!("download: HTTP {}", resp.status().as_u16())));
    }
    let total = resp.content_length();
    if total.is_some_and(|t| t > MAX_SIZE) {
        return Err(AppError::new("update_invalid", "the update is too large"));
    }
    let mut data = Vec::with_capacity(total.unwrap_or(0) as usize);
    while let Some(chunk) = resp.chunk().await.map_err(net_error)? {
        data.extend_from_slice(&chunk);
        if data.len() as u64 > MAX_SIZE {
            return Err(AppError::new("update_invalid", "the update is too large"));
        }
        progress(data.len() as u64, total);
    }
    verify(&data, &a.signature)?;
    let name = a
        .url
        .rsplit('/')
        .next()
        .filter(|n| !n.is_empty() && n.chars().all(|c| c.is_ascii_alphanumeric() || "._-".contains(c)))
        .unwrap_or(if cfg!(windows) { "FabricLink-setup.exe" } else { "FabricLink.pkg" });
    std::fs::create_dir_all(dir).map_err(|e| AppError::new("storage", e.to_string()))?;
    let path = dir.join(name);
    std::fs::write(&path, &data).map_err(|e| AppError::new("storage", e.to_string()))?;
    Ok(path)
}

/// Hands the verified installer to the system.
pub fn launch(path: &Path) -> Result<()> {
    launch_installer(path).map_err(|e| AppError::new("update_launch", e.to_string()))
}

#[cfg(windows)]
fn launch_installer(path: &Path) -> std::io::Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
    let wide = |s: &std::ffi::OsStr| s.encode_wide().chain(Some(0)).collect::<Vec<u16>>();
    // runas: the per-machine installer needs elevation (UAC prompt).
    // /P: passive (progress only); /UPDATE: in-place update (keeps the
    // service registration and OpenVPN, see windows/hooks.nsh).
    let verb = wide("runas".as_ref());
    let file = wide(path.as_os_str());
    let params = wide("/P /UPDATE".as_ref());
    let r = unsafe { ShellExecuteW(std::ptr::null_mut(), verb.as_ptr(), file.as_ptr(), params.as_ptr(), std::ptr::null(), SW_SHOWNORMAL) };
    if r as isize <= 32 {
        return Err(std::io::Error::other(format!("ShellExecute failed ({})", r as isize)));
    }
    Ok(())
}

#[cfg(target_os = "macos")]
fn launch_installer(path: &Path) -> std::io::Result<()> {
    std::process::Command::new("/usr/bin/open").arg(path).status().and_then(|s| {
        if s.success() { Ok(()) } else { Err(std::io::Error::other(format!("open exited with {s}"))) }
    })
}

#[cfg(not(any(windows, target_os = "macos")))]
fn launch_installer(_: &Path) -> std::io::Result<()> {
    Err(std::io::Error::other("updates are not supported on this platform"))
}

fn net_error(e: reqwest::Error) -> AppError {
    AppError::new("update_unavailable", e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    const FIXTURE: &[u8] = include_bytes!("../tests/fixtures/update-sample.bin");
    const FIXTURE_SIG: &str = include_str!("../tests/fixtures/update-sample.bin.sig");

    #[test]
    fn accepts_signature_from_tauri_signer() {
        // Signed with the real release key by `tauri signer sign`.
        verify(FIXTURE, FIXTURE_SIG).unwrap();
    }

    #[test]
    fn rejects_tampered_data_and_bad_signatures() {
        let mut tampered = FIXTURE.to_vec();
        tampered[0] ^= 1;
        assert_eq!(verify(&tampered, FIXTURE_SIG).unwrap_err().code, "update_signature");
        assert_eq!(verify(FIXTURE, "not base64!").unwrap_err().code, "update_signature");
        assert_eq!(verify(FIXTURE, "").unwrap_err().code, "update_signature");
    }

    #[test]
    fn rejects_signature_of_another_key() {
        use base64::Engine;
        let b64 = |s: String| base64::engine::general_purpose::STANDARD.encode(s);
        let kp = minisign::KeyPair::generate_unencrypted_keypair().unwrap();
        let sig = minisign::sign(Some(&kp.pk), &kp.sk, FIXTURE, Some("t"), Some("u")).unwrap();
        let other_pk = b64(kp.pk.to_box().unwrap().to_string());
        let sig_b64 = b64(sig.to_string());
        // Valid for its own key, not for the built-in one.
        verify_with(&other_pk, FIXTURE, &sig_b64).unwrap();
        assert_eq!(verify(FIXTURE, &sig_b64).unwrap_err().code, "update_signature");
    }

    /// Checks a release folder (the "fabriclink-release" artifact) given in
    /// FABRICLINK_TEST_RELEASE_DIR: every installer in latest.json must
    /// verify against the built-in key. Skipped otherwise.
    #[test]
    fn release_artifacts_verify() {
        let Ok(dir) = std::env::var("FABRICLINK_TEST_RELEASE_DIR") else { return };
        let dir = std::path::Path::new(&dir);
        let m: Manifest = serde_json::from_slice(&std::fs::read(dir.join("latest.json")).unwrap()).unwrap();
        assert!(!m.platforms.is_empty());
        for (platform, e) in &m.platforms {
            let file = dir.join(e.url.rsplit('/').next().unwrap());
            let data = std::fs::read(&file).unwrap();
            verify(&data, &e.signature).unwrap_or_else(|err| panic!("{platform}: {err}"));
            let mut bad = data.clone();
            let n = bad.len() / 2;
            bad[n] ^= 0xff;
            assert!(verify(&bad, &e.signature).is_err(), "{platform}: tampered installer accepted");
        }
    }

    #[test]
    fn version_order() {
        assert!(is_newer("0.2.0", "0.1.9"));
        assert!(is_newer("v1.0.0", "0.9.9"));
        assert!(is_newer("0.1.10", "0.1.9"));
        assert!(!is_newer("0.1.0", "0.1.0"));
        assert!(!is_newer("0.0.9", "0.1.0"), "no downgrades");
        assert!(!is_newer("garbage", "0.1.0"));
    }

    #[tokio::test]
    async fn check_reads_the_manifest_for_this_platform() {
        let body = format!(
            r#"{{"version":"9.9.9","notes":"n","pub_date":"2026-12-01T00:00:00Z","platforms":{{"{}":{{"url":"https://example.com/x","signature":"s"}}}}}}"#,
            platform_key()
        );
        let (url, http) = crate::api::tests_support::serve(body).await;
        let a = check(&http, &url, "0.1.0").await.unwrap().unwrap();
        assert_eq!((a.version.as_str(), a.url.as_str()), ("9.9.9", "https://example.com/x"));
        assert!(check(&http, &url, "9.9.9").await.unwrap().is_none(), "same version: nothing to do");
    }
}
