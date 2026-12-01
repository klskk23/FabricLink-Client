//! The app's log file: errors with their technical detail, warnings from
//! background work, and panics. Release builds have no console, so this is
//! what support asks for.
//!
//!   Windows  %LOCALAPPDATA%\FabricLink\app.log
//!   macOS    ~/Library/Logs/FabricLink/app.log
//!
//! Kept under 1 MiB: the previous file is renamed to app.log.1.

use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;

use crate::error::AppError;

const MAX_SIZE: u64 = 1 << 20;

static LOCK: Mutex<()> = Mutex::new(());

pub fn path() -> Option<PathBuf> {
    #[cfg(windows)]
    let base = std::env::var_os("LOCALAPPDATA").map(|d| PathBuf::from(d).join("FabricLink"));
    #[cfg(target_os = "macos")]
    let base = std::env::var_os("HOME").map(|d| PathBuf::from(d).join("Library/Logs/FabricLink"));
    #[cfg(all(unix, not(target_os = "macos")))]
    let base = std::env::var_os("HOME").map(|d| PathBuf::from(d).join(".local/state/fabriclink"));
    base.map(|d| d.join("app.log"))
}

/// Appends one timestamped line (UTC).
pub fn write(level: &str, text: &str) {
    let Some(path) = path() else { return };
    let _guard = LOCK.lock();
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    if std::fs::metadata(&path).map(|m| m.len() > MAX_SIZE).unwrap_or(false) {
        let _ = std::fs::rename(&path, path.with_extension("log.1"));
    }
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(&path) {
        let _ = writeln!(f, "{} {level} {}", timestamp(crate::store::now()), text.replace('\n', " | "));
    }
}

/// Logs a failed command or background step with its code and detail.
pub fn error(context: &str, e: &AppError) {
    write("ERROR", &format!("{context}: {} — {}", e.code, e.message));
}

/// `log` records from this crate go to the file (dependencies are left out:
/// they are noisy and say nothing about the user's problem).
struct FileLogger;

impl log::Log for FileLogger {
    fn enabled(&self, m: &log::Metadata) -> bool {
        m.level() <= log::Level::Info && m.target().starts_with("fabriclink")
    }
    fn log(&self, r: &log::Record) {
        if self.enabled(r.metadata()) {
            write(r.level().as_str(), &r.args().to_string());
        }
    }
    fn flush(&self) {}
}

static LOGGER: FileLogger = FileLogger;

pub fn init() {
    if log::set_logger(&LOGGER).is_ok() {
        log::set_max_level(log::LevelFilter::Info);
    }
}

/// "YYYY-MM-DD HH:MM:SSZ" from Unix seconds (civil-from-days, no time crate).
fn timestamp(secs: u64) -> String {
    let days = (secs / 86_400) as i64;
    let rem = secs % 86_400;
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = yoe + era * 400 + if m <= 2 { 1 } else { 0 };
    format!("{y:04}-{m:02}-{d:02} {:02}:{:02}:{:02}Z", rem / 3600, rem / 60 % 60, rem % 60)
}

#[cfg(test)]
mod tests {
    use super::timestamp;

    #[test]
    fn formats_utc() {
        assert_eq!(timestamp(0), "1970-01-01 00:00:00Z");
        assert_eq!(timestamp(1_796_098_402), "2026-12-01 04:13:22Z");
        assert_eq!(timestamp(951_782_400), "2000-02-29 00:00:00Z");
    }
}
