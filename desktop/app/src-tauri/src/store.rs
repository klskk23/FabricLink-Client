//! Local settings and the node cache (one JSON file in the app data dir).
//! Passwords are not stored here but in the system keychain.

use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::api::{Node, Profiles};

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct CachedNode {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub config: String,
    pub updated_at: String,
    /// The server no longer lists this node.
    #[serde(default)]
    pub offline: bool,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct Settings {
    /// Client API base URL in use (after any migration).
    pub server: Option<String>,
    /// The address before the last migration; tried when the new one is unreachable.
    pub previous_server: Option<String>,
    pub enterprise: Option<String>,
    pub username: Option<String>,
    pub selected_node: Option<String>,
    #[serde(default)]
    pub auto_connect: bool,
    #[serde(default)]
    pub nodes: Vec<CachedNode>,
    /// Unix seconds of the last successful refresh.
    pub last_refresh: Option<u64>,
    /// The enterprise asks for usage reports (from the last refresh).
    #[serde(default)]
    pub telemetry: bool,
}

impl Settings {
    pub fn onboarded(&self) -> bool {
        self.enterprise.is_some() && self.username.is_some()
    }

    /// Replaces the node list with the server's: order, content and
    /// membership follow the server, so removed nodes disappear. Nodes keep
    /// their id, so a renamed node stays selected. (`offline` only remains on
    /// nodes cached by versions before 1.0.0, until the first refresh.)
    pub fn apply_profiles(&mut self, p: &Profiles) {
        self.nodes = p.nodes.iter().map(cached).collect();
        self.telemetry = p.telemetry;
        if let Some(sel) = &self.selected_node {
            if !self.nodes.iter().any(|n| &n.id == sel) {
                self.selected_node = None;
            }
        }
        if self.selected_node.is_none() {
            self.selected_node = self.nodes.iter().find(|n| !n.offline).map(|n| n.id.clone());
        }
        self.last_refresh = Some(now());
    }

    /// Follows a migration directive: later requests go to the new address.
    pub fn apply_migration(&mut self, base_url: &str) -> bool {
        if self.server.as_deref() == Some(base_url) {
            return false;
        }
        self.previous_server = self.server.take();
        self.server = Some(base_url.to_string());
        true
    }
}

fn cached(n: &Node) -> CachedNode {
    CachedNode {
        id: n.id.clone(),
        name: n.name.clone(),
        kind: n.kind.clone(),
        config: n.config.clone(),
        updated_at: n.updated_at.clone(),
        offline: false,
    }
}

pub fn now() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// File-backed settings.
pub struct Store {
    path: PathBuf,
    pub settings: Settings,
}

impl Store {
    pub fn open(dir: &Path) -> Store {
        let path = dir.join("settings.json");
        let settings = std::fs::read(&path)
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default();
        Store { path, settings }
    }

    /// Writes atomically (temp file + rename), readable by the user only.
    pub fn save(&self) -> std::io::Result<()> {
        if let Some(dir) = self.path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        let tmp = self.path.with_extension("json.tmp");
        let data = serde_json::to_vec_pretty(&self.settings)?;
        write_private(&tmp, &data)?;
        std::fs::rename(&tmp, &self.path)
    }
}

#[cfg(unix)]
fn write_private(path: &Path, data: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    use std::os::unix::fs::OpenOptionsExt;
    let mut f = std::fs::OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(path)?;
    f.write_all(data)?;
    f.sync_all()
}

#[cfg(not(unix))]
fn write_private(path: &Path, data: &[u8]) -> std::io::Result<()> {
    // %APPDATA% is private to the user by default.
    std::fs::write(path, data)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn node(id: &str, name: &str) -> Node {
        Node { id: id.into(), name: name.into(), kind: "openvpn".into(), config: "client\n".into(), updated_at: "t".into() }
    }

    fn profiles(nodes: Vec<Node>) -> Profiles {
        Profiles { enterprise: "Acme0001".into(), nodes, migration: None, telemetry: true }
    }

    #[test]
    fn refresh_keeps_ids_and_drops_removed_nodes() {
        let mut s = Settings::default();
        s.apply_profiles(&profiles(vec![node("a", "A"), node("b", "B")]));
        assert_eq!(s.selected_node.as_deref(), Some("a"));
        s.selected_node = Some("b".into());
        // "b" renamed: same id, selection kept.
        s.apply_profiles(&profiles(vec![node("a", "A"), node("b", "B2")]));
        assert_eq!(s.selected_node.as_deref(), Some("b"));
        assert_eq!(s.nodes[1].name, "B2");
        // "a" removed: gone from the list.
        s.apply_profiles(&profiles(vec![node("b", "B2"), node("c", "C")]));
        let ids: Vec<_> = s.nodes.iter().map(|n| n.id.as_str()).collect();
        assert_eq!(ids, vec!["b", "c"]);
        // The selected node removed: the first remaining node is selected.
        s.apply_profiles(&profiles(vec![node("c", "C")]));
        assert_eq!(s.selected_node.as_deref(), Some("c"));
        // Offline entries cached by older versions are dropped too.
        s.nodes.push(CachedNode { offline: true, ..s.nodes[0].clone() });
        s.nodes[1].id = "old".into();
        s.apply_profiles(&profiles(vec![node("c", "C")]));
        assert!(s.nodes.iter().all(|n| !n.offline) && s.nodes.len() == 1);
    }

    #[test]
    fn refresh_records_whether_to_report_usage() {
        let mut s = Settings::default();
        s.apply_profiles(&profiles(vec![node("a", "A")]));
        assert!(s.telemetry);
        let mut off = profiles(vec![node("a", "A")]);
        off.telemetry = false;
        s.apply_profiles(&off);
        assert!(!s.telemetry);
    }

    #[test]
    fn migration_keeps_previous_address() {
        let mut s = Settings { server: Some("https://old.example.com".into()), ..Default::default() };
        assert!(s.apply_migration("https://new.example.com"));
        assert!(!s.apply_migration("https://new.example.com"));
        assert_eq!(s.server.as_deref(), Some("https://new.example.com"));
        assert_eq!(s.previous_server.as_deref(), Some("https://old.example.com"));
    }

    #[test]
    fn save_and_reload() {
        let dir = tempfile::tempdir().unwrap();
        let mut st = Store::open(dir.path());
        assert_eq!(st.settings, Settings::default());
        st.settings.enterprise = Some("Acme0001".into());
        st.save().unwrap();
        assert_eq!(Store::open(dir.path()).settings.enterprise.as_deref(), Some("Acme0001"));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(dir.path().join("settings.json")).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
    }
}
