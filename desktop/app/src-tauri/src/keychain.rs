//! VPN passwords in the system keychain (Windows Credential Manager, macOS
//! Keychain). One entry per enterprise and username.

use crate::error::{AppError, Result};

const SERVICE: &str = "FabricLink";

fn entry(enterprise: &str, username: &str) -> Result<keyring::Entry> {
    keyring::Entry::new(SERVICE, &format!("{enterprise}/{username}"))
        .map_err(|e| AppError::new("keychain", e.to_string()))
}

pub fn save(enterprise: &str, username: &str, password: &str) -> Result<()> {
    entry(enterprise, username)?
        .set_password(password)
        .map_err(|e| AppError::new("keychain", e.to_string()))
}

pub fn load(enterprise: &str, username: &str) -> Result<String> {
    match entry(enterprise, username)?.get_password() {
        Ok(p) => Ok(p),
        Err(keyring::Error::NoEntry) => Err(AppError::new("no_credentials", "no saved password")),
        Err(e) => Err(AppError::new("keychain", e.to_string())),
    }
}

pub fn delete(enterprise: &str, username: &str) -> Result<()> {
    match entry(enterprise, username)?.delete_credential() {
        Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
        Err(e) => Err(AppError::new("keychain", e.to_string())),
    }
}
