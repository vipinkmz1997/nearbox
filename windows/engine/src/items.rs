//! Turning dropped or picked paths into the list of files to send.

use std::io;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

#[derive(Debug, Clone)]
pub struct SendItem {
    /// Relative path in the offer (`Trip/beach.jpg`).
    pub rel: String,
    pub path: PathBuf,
    pub size: u64,
    pub mtime_ms: u64,
}

#[derive(Debug, Clone, Default)]
pub struct Selection {
    pub files: Vec<SendItem>,
    pub empty_dirs: Vec<String>,
}

impl Selection {
    pub fn total_bytes(&self) -> u64 {
        self.files.iter().map(|f| f.size).sum()
    }
}

fn mtime(m: &std::fs::Metadata) -> u64 {
    m.modified().ok().and_then(|t| t.duration_since(UNIX_EPOCH).ok()).map(|d| d.as_millis() as u64).unwrap_or(0)
}

fn name_of(p: &Path) -> String {
    p.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_else(|| "file".into())
}

/// Files are sent by their name; folders keep their structure under their own name.
/// Symbolic links are skipped.
pub fn collect(paths: &[PathBuf]) -> io::Result<Selection> {
    let mut sel = Selection::default();
    for p in paths {
        let m = std::fs::symlink_metadata(p)?;
        if m.file_type().is_symlink() {
            continue;
        }
        if m.is_dir() {
            walk(p, &name_of(p), &mut sel)?;
        } else if m.is_file() {
            sel.files.push(SendItem { rel: name_of(p), path: p.clone(), size: m.len(), mtime_ms: mtime(&m) });
        }
    }
    Ok(sel)
}

fn walk(dir: &Path, rel: &str, sel: &mut Selection) -> io::Result<()> {
    let mut entries: Vec<_> = std::fs::read_dir(dir)?.flatten().collect();
    entries.sort_by_key(|e| e.file_name());
    let before = sel.files.len() + sel.empty_dirs.len();
    for e in entries {
        let Ok(m) = std::fs::symlink_metadata(e.path()) else { continue };
        let child_rel = format!("{rel}/{}", e.file_name().to_string_lossy());
        if m.file_type().is_symlink() {
            continue;
        } else if m.is_dir() {
            walk(&e.path(), &child_rel, sel)?;
        } else if m.is_file() {
            sel.files.push(SendItem { rel: child_rel, path: e.path(), size: m.len(), mtime_ms: mtime(&m) });
        }
    }
    if sel.files.len() + sel.empty_dirs.len() == before {
        sel.empty_dirs.push(rel.to_string());
    }
    Ok(())
}
