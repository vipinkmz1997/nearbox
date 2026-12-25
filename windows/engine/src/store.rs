//! Filesystem receive store: staging, resume, integrity-checked finalisation,
//! no overwrites and no escaping the receive folder.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use serde::{Deserialize, Serialize};

use crate::crypto::{sha256_hex, Hasher};
use crate::paths::unique_name;

pub const STAGING: &str = ".nearbox-parts";
pub const MAX_PART_AGE: Duration = Duration::from_secs(7 * 24 * 3600);

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct State {
    /// Top-level folder name in the offer -> folder name used on disk.
    top: BTreeMap<String, String>,
    /// Partial key -> finished file (saved name relative to root, full hash).
    done: BTreeMap<String, DoneEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct DoneEntry {
    name: String,
    h: String,
}

pub enum Existing {
    None,
    /// `len` bytes of partial data, with the hasher state after them.
    Partial { len: u64, hasher: Hasher },
    /// Already received completely in an earlier attempt of this transfer.
    Done { name: String, hash: String },
}

pub struct FsStore {
    pub root: PathBuf,
    pub staging: PathBuf,
}

impl FsStore {
    pub fn new(root: &Path) -> io::Result<FsStore> {
        std::fs::create_dir_all(root)?;
        let staging = root.join(STAGING);
        std::fs::create_dir_all(&staging)?;
        #[cfg(windows)]
        hide(&staging);
        Ok(FsStore { root: root.to_path_buf(), staging })
    }

    /// Deletes staging files older than 7 days. Returns how many were removed.
    pub fn cleanup_old(&self) -> usize {
        let mut n = 0;
        if let Ok(rd) = std::fs::read_dir(&self.staging) {
            for e in rd.flatten() {
                let old = e
                    .metadata()
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|t| SystemTime::now().duration_since(t).ok())
                    .map(|age| age > MAX_PART_AGE)
                    .unwrap_or(false);
                if old && std::fs::remove_file(e.path()).is_ok() {
                    n += 1;
                }
            }
        }
        n
    }

    /// `files` are already-sanitised (path, size, mtime) triples in offer order.
    pub fn session(&self, sender_id: &str, transfer_id: &str, files: &[(String, u64, u64)], dirs: &[String], merge: bool) -> io::Result<Session> {
        // merge: folder sync, so the top folder is reused instead of getting a new name.
        let tid: String = transfer_id.chars().filter(|c| c.is_ascii_hexdigit()).take(32).collect();
        let state_path = self.staging.join(format!("{}-{}.json", &sender_id[..16.min(sender_id.len())], tid));
        let mut state: State = std::fs::read(&state_path)
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .unwrap_or_default();

        // Decide top-level folder names once per transfer.
        let mut tops: Vec<String> = Vec::new();
        for rel in files.iter().map(|f| &f.0).filter(|r| r.contains('/')).chain(dirs.iter()) {
            let t = rel.split('/').next().unwrap().to_string();
            if !tops.contains(&t) {
                tops.push(t);
            }
        }
        let mut chosen: HashSet<String> = state.top.values().cloned().collect();
        for t in tops {
            if state.top.contains_key(&t) {
                continue;
            }
            if merge {
                state.top.insert(t.clone(), t);
                continue;
            }
            let name = unique_name(&t, |n| exists(&self.root.join(n)) || chosen.contains(n));
            chosen.insert(name.clone());
            state.top.insert(t, name);
        }

        let mut seen: HashMap<String, u32> = HashMap::new();
        let sfiles = files
            .iter()
            .map(|(rel, size, mtime)| {
                let occ = seen.entry(rel.clone()).or_insert(0);
                let mut key_src = Vec::new();
                for part in [sender_id.as_bytes(), rel.as_bytes(), size.to_string().as_bytes(), mtime.to_string().as_bytes()] {
                    key_src.extend_from_slice(part);
                    key_src.push(0);
                }
                key_src.extend_from_slice(occ.to_string().as_bytes());
                *occ += 1;
                let key = sha256_hex(&key_src)[..32].to_string();
                let part = self.staging.join(format!("{key}.part"));
                SFile { rel: rel.clone(), size: *size, key, part }
            })
            .collect();

        let s = Session {
            root: self.root.clone(),
            state_path,
            state,
            files: sfiles,
            dirs: dirs.to_vec(),
        };
        s.save()?;
        Ok(s)
    }
}

struct SFile {
    rel: String,
    size: u64,
    key: String,
    part: PathBuf,
}

pub struct Session {
    root: PathBuf,
    state_path: PathBuf,
    state: State,
    files: Vec<SFile>,
    dirs: Vec<String>,
}

fn exists(p: &Path) -> bool {
    std::fs::symlink_metadata(p).is_ok()
}

#[cfg(windows)]
fn hide(p: &Path) {
    use std::os::windows::ffi::OsStrExt;
    let mut w: Vec<u16> = p.as_os_str().encode_wide().collect();
    w.push(0);
    unsafe {
        windows_sys::Win32::Storage::FileSystem::SetFileAttributesW(
            w.as_ptr(),
            windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_HIDDEN,
        );
    }
}

/// Reads a partial file and returns its length and hash state.
pub fn hash_prefix(path: &Path, max: u64) -> io::Result<(u64, Hasher)> {
    let mut f = std::fs::File::open(path)?;
    let mut h = Hasher::new();
    let mut buf = vec![0u8; crate::CHUNK];
    let mut total = 0u64;
    while total < max {
        let want = ((max - total) as usize).min(buf.len());
        let n = f.read(&mut buf[..want])?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
        total += n as u64;
    }
    Ok((total, h))
}

impl Session {
    fn save(&self) -> io::Result<()> {
        let tmp = self.state_path.with_extension("tmp");
        std::fs::write(&tmp, serde_json::to_vec(&self.state)?)?;
        std::fs::rename(&tmp, &self.state_path)
    }

    pub fn len(&self) -> usize {
        self.files.len()
    }

    pub fn is_empty(&self) -> bool {
        self.files.is_empty()
    }

    /// What we already hold for file `i` (reads partial data to hash it).
    pub fn existing(&self, i: usize) -> io::Result<Existing> {
        let f = &self.files[i];
        if let Some(d) = self.state.done.get(&f.key) {
            if exists(&self.root.join(&d.name)) {
                return Ok(Existing::Done { name: d.name.clone(), hash: d.h.clone() });
            }
        }
        match std::fs::metadata(&f.part) {
            Ok(m) if m.is_file() && m.len() > 0 => {
                if m.len() > f.size {
                    let _ = std::fs::remove_file(&f.part);
                    return Ok(Existing::None);
                }
                let (len, hasher) = hash_prefix(&f.part, f.size)?;
                Ok(Existing::Partial { len, hasher })
            }
            _ => Ok(Existing::None),
        }
    }

    /// Opens the staging file for writing, positioned at `offset`.
    pub async fn open(&self, i: usize, offset: u64) -> io::Result<tokio::fs::File> {
        use tokio::io::AsyncSeekExt;
        let f = &self.files[i];
        let mut file = tokio::fs::OpenOptions::new().create(true).write(true).truncate(false).open(&f.part).await?;
        file.set_len(offset).await?;
        file.seek(io::SeekFrom::Start(offset)).await?;
        Ok(file)
    }

    fn mapped(&self, rel: &str) -> String {
        match rel.split_once('/') {
            Some((top, rest)) => {
                let t = self.state.top.get(top).cloned().unwrap_or_else(|| top.to_string());
                format!("{t}/{rest}")
            }
            None => rel.to_string(),
        }
    }

    /// Checks that `dir` (after creating it) is inside the receive folder.
    fn safe_dir(&self, rel_dir: &str) -> io::Result<PathBuf> {
        let mut p = self.root.clone();
        for comp in rel_dir.split('/').filter(|c| !c.is_empty()) {
            p.push(comp);
            match std::fs::symlink_metadata(&p) {
                Ok(m) if m.file_type().is_symlink() => {
                    return Err(io::Error::new(io::ErrorKind::PermissionDenied, "refusing to follow a link"))
                }
                Ok(m) if m.is_dir() => {}
                Ok(_) => return Err(io::Error::new(io::ErrorKind::AlreadyExists, "a file is in the way")),
                Err(_) => std::fs::create_dir(&p)?,
            }
        }
        let root = std::fs::canonicalize(&self.root)?;
        let canon = std::fs::canonicalize(&p)?;
        if !canon.starts_with(&root) {
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, "path escapes the receive folder"));
        }
        Ok(p)
    }

    /// Moves a verified file to its final, unique name. Returns that name relative to root.
    pub fn finalize(&mut self, i: usize, hash: &str) -> io::Result<String> {
        let rel = self.mapped(&self.files[i].rel);
        let (dir_rel, name) = match rel.rsplit_once('/') {
            Some((d, n)) => (d.to_string(), n.to_string()),
            None => (String::new(), rel.clone()),
        };
        let dir = self.safe_dir(&dir_rel)?;
        let mut attempt = 0;
        loop {
            let final_name = unique_name(&name, |n| exists(&dir.join(n)));
            let target = dir.join(&final_name);
            // Reserve the name atomically so nothing existing is ever replaced.
            match std::fs::OpenOptions::new().write(true).create_new(true).open(&target) {
                Ok(_) => {}
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists && attempt < 100 => {
                    attempt += 1;
                    continue;
                }
                Err(e) => return Err(e),
            }
            if let Err(e) = std::fs::rename(&self.files[i].part, &target) {
                let _ = std::fs::remove_file(&target);
                return Err(e);
            }
            let saved = if dir_rel.is_empty() { final_name } else { format!("{dir_rel}/{final_name}") };
            let key = self.files[i].key.clone();
            self.state.done.insert(key, DoneEntry { name: saved.clone(), h: hash.to_string() });
            let _ = self.save();
            return Ok(saved);
        }
    }

    /// Deletes the partial data of file `i` (hash mismatch).
    pub fn discard(&self, i: usize) {
        let _ = std::fs::remove_file(&self.files[i].part);
    }

    /// Creates the empty folders that were part of the offer.
    pub fn create_dirs(&self) -> io::Result<()> {
        for d in &self.dirs {
            self.safe_dir(&self.mapped(d))?;
        }
        Ok(())
    }

    /// The transfer is over (completely received): forget its state.
    pub fn complete(&self) {
        let _ = std::fs::remove_file(&self.state_path);
    }

    /// Cancelled by a user: delete every partial file and the state.
    pub fn discard_all(&self) {
        for f in &self.files {
            let _ = std::fs::remove_file(&f.part);
        }
        self.complete();
    }

    pub fn size(&self, i: usize) -> u64 {
        self.files[i].size
    }

    pub fn rel(&self, i: usize) -> &str {
        &self.files[i].rel
    }
}
