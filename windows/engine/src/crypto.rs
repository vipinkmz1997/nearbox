use ring::digest;
use ring::rand::{SecureRandom, SystemRandom};

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    SystemRandom::new().fill(&mut b).expect("system random");
    b
}

pub fn random_hex(n: usize) -> String {
    let mut b = vec![0u8; n];
    SystemRandom::new().fill(&mut b).expect("system random");
    hex::encode(b)
}

pub fn sha256(data: &[u8]) -> [u8; 32] {
    let d = digest::digest(&digest::SHA256, data);
    let mut out = [0u8; 32];
    out.copy_from_slice(d.as_ref());
    out
}

pub fn sha256_hex(data: &[u8]) -> String {
    hex::encode(sha256(data))
}

/// Streaming SHA-256 whose state can be cloned (used to continue a resumed file).
#[derive(Clone)]
pub struct Hasher(digest::Context);

impl Hasher {
    pub fn new() -> Self {
        Hasher(digest::Context::new(&digest::SHA256))
    }
    pub fn update(&mut self, data: &[u8]) {
        self.0.update(data)
    }
    pub fn hex(self) -> String {
        hex::encode(self.0.finish().as_ref())
    }
}

impl Default for Hasher {
    fn default() -> Self {
        Self::new()
    }
}

/// Six-digit pairing code (protocol section 4).
pub fn sas_code(id_sender: &str, id_receiver: &str, nonce_a: &str, nonce_b: &str) -> Option<String> {
    let mut buf = Vec::with_capacity(13 + 128);
    buf.extend_from_slice(b"NEARBOX-SAS-1");
    for h in [id_sender, id_receiver, nonce_a, nonce_b] {
        let b = hex::decode(h).ok()?;
        if b.len() != 32 {
            return None;
        }
        buf.extend_from_slice(&b);
    }
    let h = sha256(&buf);
    let n = u32::from_be_bytes([h[0], h[1], h[2], h[3]]) % 1_000_000;
    Some(format!("{n:06}"))
}

/// Constant-time-ish comparison of two hex strings.
pub fn eq_hex(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x.to_ascii_lowercase() ^ y.to_ascii_lowercase())) == 0
}
