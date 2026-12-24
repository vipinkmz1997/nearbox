//! "Connect directly": the PC hosts its own small Wi-Fi network (Wi-Fi Direct
//! legacy mode), so a phone can join it with no router and no internet.
//! Needs a Wi-Fi adapter whose driver supports it; errors are shown to the user.

use serde_json::{json, Value};

/// Address Windows gives the PC on a network it hosts.
pub const HOST_IP: &str = "192.168.137.1";

#[cfg(windows)]
pub const SUPPORTED: bool = true;
#[cfg(not(windows))]
pub const SUPPORTED: bool = false;

pub struct Hotspot {
    pub ssid: String,
    pub password: String,
    #[cfg(windows)]
    publisher: windows::Devices::WiFiDirect::WiFiDirectAdvertisementPublisher,
}

fn random_text(n: usize, alphabet: &[u8]) -> String {
    let bytes = nearbox_app_random(n);
    bytes.iter().map(|b| alphabet[*b as usize % alphabet.len()] as char).collect()
}

fn nearbox_app_random(n: usize) -> Vec<u8> {
    // Seeded from the OS through the engine's hex random helper.
    let hex = nearbox_app::random_hex(n);
    (0..n).map(|i| u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).unwrap_or(0)).collect()
}

impl Hotspot {
    pub fn info(&self) -> Value {
        json!({ "ssid": self.ssid, "password": self.password, "ip": HOST_IP })
    }

    #[cfg(windows)]
    pub fn start() -> Result<Hotspot, String> {
        use windows::core::HSTRING;
        use windows::Devices::WiFiDirect::{
            WiFiDirectAdvertisementListenStateDiscoverability, WiFiDirectAdvertisementPublisher, WiFiDirectAdvertisementPublisherStatus,
        };
        use windows::Security::Credentials::PasswordCredential;

        let ssid = format!("DIRECT-NB-{}", random_text(4, b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789"));
        let password = random_text(12, b"abcdefghijkmnpqrstuvwxyz23456789");
        let fail = |what: &str, e: windows::core::Error| {
            format!("Your PC's Wi-Fi couldn't start its own network ({what}: {}). Use the phone's hotspot instead.", e.message())
        };
        let publisher = WiFiDirectAdvertisementPublisher::new().map_err(|e| fail("publisher", e))?;
        let adv = publisher.Advertisement().map_err(|e| fail("advertisement", e))?;
        adv.SetListenStateDiscoverability(WiFiDirectAdvertisementListenStateDiscoverability::Normal).map_err(|e| fail("discoverability", e))?;
        let legacy = adv.LegacySettings().map_err(|e| fail("legacy settings", e))?;
        legacy.SetIsEnabled(true).map_err(|e| fail("legacy mode", e))?;
        legacy.SetSsid(&HSTRING::from(ssid.as_str())).map_err(|e| fail("network name", e))?;
        let cred = PasswordCredential::new().map_err(|e| fail("password", e))?;
        cred.SetPassword(&HSTRING::from(password.as_str())).map_err(|e| fail("password", e))?;
        legacy.SetPassphrase(&cred).map_err(|e| fail("password", e))?;
        publisher.Start().map_err(|e| fail("start", e))?;
        for _ in 0..30 {
            match publisher.Status() {
                Ok(s) if s == WiFiDirectAdvertisementPublisherStatus::Started => {
                    return Ok(Hotspot { ssid, password, publisher });
                }
                Ok(s) if s == WiFiDirectAdvertisementPublisherStatus::Aborted => {
                    return Err("Your PC's Wi-Fi adapter refused to host a network. Use the phone's hotspot instead.".into());
                }
                _ => std::thread::sleep(std::time::Duration::from_millis(100)),
            }
        }
        let _ = publisher.Stop();
        Err("Your PC's Wi-Fi didn't start its own network in time. Use the phone's hotspot instead.".into())
    }

    #[cfg(not(windows))]
    pub fn start() -> Result<Hotspot, String> {
        let _ = random_text(1, b"a");
        Err("Hosting a network is only available on Windows.".into())
    }
}

#[cfg(windows)]
impl Drop for Hotspot {
    fn drop(&mut self) {
        let _ = self.publisher.Stop();
    }
}
