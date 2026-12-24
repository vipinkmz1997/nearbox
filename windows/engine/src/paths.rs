//! Safe names (protocol section 6) and no-overwrite naming (section 7).

const RESERVED: [&str; 22] = [
    "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2",
    "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
];

fn fix_component(c: &str) -> String {
    let mut s: String = c
        .chars()
        .map(|ch| if (ch as u32) < 0x20 || ch as u32 == 0x7f || "<>:\"|?*".contains(ch) { '_' } else { ch })
        .collect();
    while s.ends_with('.') || s.ends_with(' ') {
        s.pop();
    }
    if s.is_empty() {
        s.push('_');
    }
    let base = s.split('.').next().unwrap_or("").to_ascii_uppercase();
    if RESERVED.contains(&base.as_str()) {
        s.insert(0, '_');
    }
    if s.len() > 255 {
        let ext = match s.rfind('.') {
            Some(d) if d > 0 && s.len() - d <= 32 => s[d..].to_string(),
            _ => String::new(),
        };
        let mut stem: String = s[..s.len() - ext.len()].to_string();
        while stem.len() + ext.len() > 255 {
            stem.pop();
        }
        s = stem + &ext;
    }
    s
}

/// Returns the safe relative path, or `None` if the path must be rejected.
pub fn sanitize(path: &str) -> Option<String> {
    if path.is_empty() || path.len() > 4096 {
        return None;
    }
    let p = path.replace('\\', "/");
    let b = p.as_bytes();
    if p.starts_with('/') || (b.len() >= 2 && b[0].is_ascii_alphabetic() && b[1] == b':') {
        return None;
    }
    let mut parts = Vec::new();
    for comp in p.split('/') {
        match comp {
            "" | "." => continue,
            ".." => return None,
            c => parts.push(c),
        }
    }
    if parts.is_empty() || parts.len() > 64 {
        return None;
    }
    Some(parts.iter().map(|c| fix_component(c)).collect::<Vec<_>>().join("/"))
}

/// `photo.jpg` -> `photo (1).jpg` ... until `exists` returns false.
pub fn unique_name(name: &str, exists: impl Fn(&str) -> bool) -> String {
    if !exists(name) {
        return name.to_string();
    }
    let (stem, ext) = match name.rfind('.') {
        Some(d) if d > 0 => (&name[..d], &name[d..]),
        _ => (name, ""),
    };
    let mut n = 1u32;
    loop {
        let cand = format!("{stem} ({n}){ext}");
        if !exists(&cand) {
            return cand;
        }
        n += 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;

    fn vectors(name: &str) -> serde_json::Value {
        let p = concat!(env!("CARGO_MANIFEST_DIR"), "/../../protocol/test-vectors/");
        serde_json::from_str(&std::fs::read_to_string(format!("{p}{name}")).unwrap()).unwrap()
    }

    #[test]
    fn path_vectors() {
        let v = vectors("paths.json");
        let cases = v.as_array().unwrap();
        assert!(cases.len() > 40);
        for c in cases {
            let input = c["in"].as_str().unwrap();
            let want = c["out"].as_str().map(|s| s.to_string());
            assert_eq!(sanitize(input), want, "input {input:?}");
        }
    }

    #[test]
    fn name_vectors() {
        for c in vectors("names.json").as_array().unwrap() {
            let existing: HashSet<String> =
                c["existing"].as_array().unwrap().iter().map(|e| e.as_str().unwrap().to_string()).collect();
            let got = unique_name(c["name"].as_str().unwrap(), |n| existing.contains(n));
            assert_eq!(got, c["out"].as_str().unwrap());
        }
    }

    #[test]
    fn sanitized_output_is_stable() {
        // Sanitising an already-safe path must not change it.
        for c in vectors("paths.json").as_array().unwrap() {
            if let Some(out) = c["out"].as_str() {
                assert_eq!(sanitize(out).as_deref(), Some(out));
            }
        }
    }
}
