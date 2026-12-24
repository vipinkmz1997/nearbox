use std::fmt;

#[derive(Debug)]
pub enum Error {
    Io(std::io::Error),
    Tls(String),
    Protocol(String),
    /// The peer is not the device we expected (possible impostor).
    WrongPeer { expected: String, got: String },
    Timeout(&'static str),
    Cancelled { pause: bool },
    /// The other side cancelled.
    PeerCancelled(String),
    Declined(String),
}

pub type Result<T> = std::result::Result<T, Error>;

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Io(e) => write!(f, "{e}"),
            Error::Tls(e) => write!(f, "secure connection failed: {e}"),
            Error::Protocol(e) => write!(f, "protocol error: {e}"),
            Error::WrongPeer { .. } => write!(f, "the other device's identity changed"),
            Error::Timeout(what) => write!(f, "timed out waiting for {what}"),
            Error::Cancelled { pause: true } => write!(f, "paused"),
            Error::Cancelled { pause: false } => write!(f, "cancelled"),
            Error::PeerCancelled(r) => write!(f, "cancelled on the other device ({r})"),
            Error::Declined(r) => write!(f, "declined: {r}"),
        }
    }
}

impl std::error::Error for Error {}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Error::Io(e)
    }
}

impl From<rustls::Error> for Error {
    fn from(e: rustls::Error) -> Self {
        Error::Tls(e.to_string())
    }
}

impl From<serde_json::Error> for Error {
    fn from(e: serde_json::Error) -> Self {
        Error::Protocol(format!("bad message: {e}"))
    }
}

pub fn proto<T>(msg: impl Into<String>) -> Result<T> {
    Err(Error::Protocol(msg.into()))
}
