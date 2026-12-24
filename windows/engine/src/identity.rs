//! Device identity: one P-256 key and self-signed certificate per install.

use std::path::Path;

use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

use crate::crypto::sha256_hex;
use crate::error::{Error, Result};

#[derive(Clone)]
pub struct Identity {
    pub cert_der: Vec<u8>,
    pub key_pkcs8: Vec<u8>,
    pub device_id: String,
}

impl Identity {
    pub fn generate() -> Result<Identity> {
        let ck = rcgen::generate_simple_self_signed(vec!["nearbox".to_string()])
            .map_err(|e| Error::Tls(format!("key generation failed: {e}")))?;
        let cert_der = ck.cert.der().to_vec();
        let key_pkcs8 = ck.signing_key.serialize_der();
        Identity::from_parts(cert_der, key_pkcs8)
    }

    pub fn from_parts(cert_der: Vec<u8>, key_pkcs8: Vec<u8>) -> Result<Identity> {
        let device_id = device_id_from_cert(&cert_der).ok_or_else(|| Error::Tls("invalid certificate".into()))?;
        Ok(Identity { cert_der, key_pkcs8, device_id })
    }

    /// Loads `identity.cert` and `identity.key` from `dir`, creating them on first run.
    pub fn load_or_create(dir: &Path) -> Result<Identity> {
        let c = dir.join("identity.cert");
        let k = dir.join("identity.key");
        if let (Ok(cert), Ok(key)) = (std::fs::read(&c), std::fs::read(&k)) {
            if let Ok(id) = Identity::from_parts(cert, key) {
                // Only keep it if TLS can actually use the key.
                if crate::tls::server_config(&id).is_ok() {
                    return Ok(id);
                }
            }
        }
        std::fs::create_dir_all(dir)?;
        let id = Identity::generate()?;
        std::fs::write(&c, &id.cert_der)?;
        std::fs::write(&k, &id.key_pkcs8)?;
        Ok(id)
    }

    pub fn cert(&self) -> CertificateDer<'static> {
        CertificateDer::from(self.cert_der.clone())
    }

    pub fn key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(self.key_pkcs8.clone()))
    }

    pub fn short_id(&self) -> String {
        short_id(&self.device_id)
    }
}

pub fn short_id(id: &str) -> String {
    if id.len() >= 8 {
        format!("{}-{}", &id[0..4], &id[4..8])
    } else {
        id.to_string()
    }
}

/// Reads one DER TLV. Returns (tag, content, whole element, rest).
fn tlv(b: &[u8]) -> Option<(u8, &[u8], &[u8], &[u8])> {
    if b.len() < 2 {
        return None;
    }
    let tag = b[0];
    let (len, hdr) = if b[1] < 0x80 {
        (b[1] as usize, 2)
    } else {
        let n = (b[1] & 0x7f) as usize;
        if n == 0 || n > 4 || b.len() < 2 + n {
            return None;
        }
        let mut l = 0usize;
        for &x in &b[2..2 + n] {
            l = (l << 8) | x as usize;
        }
        (l, 2 + n)
    };
    if b.len() < hdr + len {
        return None;
    }
    Some((tag, &b[hdr..hdr + len], &b[..hdr + len], &b[hdr + len..]))
}

/// Device ID = hex SHA-256 of the certificate's DER SubjectPublicKeyInfo.
pub fn device_id_from_cert(cert: &[u8]) -> Option<String> {
    let (_, cert_c, _, _) = tlv(cert)?;
    let (_, tbs, _, _) = tlv(cert_c)?;
    let mut rest = tbs;
    let (tag, _, _, r) = tlv(rest)?;
    if tag == 0xA0 {
        rest = r; // explicit version
    }
    // serial, signature algorithm, issuer, validity, subject
    for _ in 0..5 {
        let (_, _, _, r) = tlv(rest)?;
        rest = r;
    }
    let (tag, _, spki, _) = tlv(rest)?;
    if tag != 0x30 {
        return None;
    }
    Some(sha256_hex(spki))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn identity_vectors() {
        let p = concat!(env!("CARGO_MANIFEST_DIR"), "/../../protocol/test-vectors/identity.json");
        let v: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(p).unwrap()).unwrap();
        for c in v.as_array().unwrap() {
            let der = hex::decode(c["certDer"].as_str().unwrap()).unwrap();
            assert_eq!(device_id_from_cert(&der).unwrap(), c["deviceId"].as_str().unwrap());
        }
    }

    #[test]
    fn generate_and_reload() {
        let dir = tempfile::tempdir().unwrap();
        let a = Identity::load_or_create(dir.path()).unwrap();
        let b = Identity::load_or_create(dir.path()).unwrap();
        assert_eq!(a.device_id, b.device_id);
        assert_eq!(a.device_id.len(), 64);
        let c = Identity::generate().unwrap();
        assert_ne!(a.device_id, c.device_id);
    }

    #[test]
    fn sas_vectors() {
        let p = concat!(env!("CARGO_MANIFEST_DIR"), "/../../protocol/test-vectors/sas.json");
        let v: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(p).unwrap()).unwrap();
        for c in v.as_array().unwrap() {
            let s = |k: &str| c[k].as_str().unwrap().to_string();
            assert_eq!(crate::crypto::sas_code(&s("idS"), &s("idR"), &s("nA"), &s("nB")).unwrap(), s("code"));
        }
    }
}
