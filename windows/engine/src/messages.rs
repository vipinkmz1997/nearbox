use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WireFile {
    pub p: String,
    pub s: u64,
    #[serde(default)]
    pub m: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AcceptFile {
    pub o: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub h: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DoneFile {
    pub i: usize,
    pub ok: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub err: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "lowercase")]
pub enum Msg {
    Hello {
        v: u32,
        name: String,
        dev: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        commit: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        nonce: Option<String>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        token: Option<String>,
    },
    Reveal {
        nonce: String,
    },
    Offer {
        id: String,
        files: Vec<WireFile>,
        #[serde(default)]
        dirs: Vec<String>,
        /// A short text or copied clipboard, sent instead of (or with) files.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        text: Option<String>,
        /// Folder sync: files go into this folder on the receiver, merged with what is there.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        sync: Option<String>,
        /// A chat message (with `text`): shown in the conversation, not put on the clipboard.
        #[serde(default, skip_serializing_if = "std::ops::Not::not")]
        chat: bool,
        /// Screen mirroring: the sender wants to show its screen (no files, no text).
        #[serde(default, skip_serializing_if = "Option::is_none")]
        mirror: Option<MirrorOffer>,
    },
    Accept {
        files: Vec<AcceptFile>,
    },
    Decline {
        reason: String,
    },
    File {
        i: usize,
        o: u64,
    },
    End {
        i: usize,
        h: String,
    },
    Fin,
    Done {
        files: Vec<DoneFile>,
    },
    Cancel {
        #[serde(default)]
        reason: String,
    },
    /// Keeps a mirroring connection alive while nothing else is sent.
    Ping,
}

/// What a mirroring sender offers: its picture size and whether sound comes too.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct MirrorOffer {
    pub w: u32,
    pub h: u32,
    #[serde(default)]
    pub audio: bool,
    /// Audio sample rate (PCM s16le) and channels.
    #[serde(default = "default_rate")]
    pub rate: u32,
    #[serde(default = "default_ch")]
    pub ch: u32,
}

fn default_rate() -> u32 {
    48_000
}
fn default_ch() -> u32 {
    2
}

impl Msg {
    pub fn name(&self) -> &'static str {
        match self {
            Msg::Hello { .. } => "hello",
            Msg::Reveal { .. } => "reveal",
            Msg::Offer { .. } => "offer",
            Msg::Accept { .. } => "accept",
            Msg::Decline { .. } => "decline",
            Msg::File { .. } => "file",
            Msg::End { .. } => "end",
            Msg::Fin => "fin",
            Msg::Done { .. } => "done",
            Msg::Cancel { .. } => "cancel",
            Msg::Ping => "ping",
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wire_format() {
        let s = serde_json::to_string(&Msg::Fin).unwrap();
        assert_eq!(s, r#"{"t":"fin"}"#);
        let m: Msg = serde_json::from_str(r#"{"t":"file","i":3,"o":7,"future":"ignored"}"#).unwrap();
        assert!(matches!(m, Msg::File { i: 3, o: 7 }));
        let a = serde_json::to_string(&Msg::Accept { files: vec![AcceptFile { o: 0, h: None }] }).unwrap();
        assert_eq!(a, r#"{"t":"accept","files":[{"o":0}]}"#);
    }
}
