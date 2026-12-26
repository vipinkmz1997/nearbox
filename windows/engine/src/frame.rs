//! Frame layer: `type u8 | length u32 BE | payload`.

use std::time::Duration;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

use crate::error::{proto, Error, Result};
use crate::messages::Msg;

pub const T_JSON: u8 = 1;
pub const T_DATA: u8 = 2;
/// Screen mirroring: `kind u8 | flags u8 | pts u64 BE (microseconds) | data`.
pub const T_MEDIA: u8 = 3;
pub const MAX_JSON: usize = 16 << 20;
pub const MAX_DATA: usize = 1 << 20;
/// Largest media frame (a key frame of a high-bitrate screen).
pub const MAX_MEDIA: usize = 4 << 20;
/// Bytes before the media data.
pub const MEDIA_HDR: usize = 10;

pub enum Frame {
    Msg(Msg),
    /// Data was read into the caller's buffer; value is its length.
    Data(usize),
    /// A media frame was read into the caller's buffer; value is its length (header included).
    Media(usize),
}

pub async fn write_msg<W: AsyncWrite + Unpin>(w: &mut W, m: &Msg) -> Result<()> {
    let body = serde_json::to_vec(m)?;
    let mut hdr = [0u8; 5];
    hdr[0] = T_JSON;
    hdr[1..].copy_from_slice(&(body.len() as u32).to_be_bytes());
    w.write_all(&hdr).await?;
    w.write_all(&body).await?;
    w.flush().await?;
    Ok(())
}

pub async fn write_data<W: AsyncWrite + Unpin>(w: &mut W, data: &[u8]) -> Result<()> {
    debug_assert!(!data.is_empty() && data.len() <= MAX_DATA);
    let mut hdr = [0u8; 5];
    hdr[0] = T_DATA;
    hdr[1..].copy_from_slice(&(data.len() as u32).to_be_bytes());
    w.write_all(&hdr).await?;
    w.write_all(data).await?;
    Ok(())
}

/// Reads one frame. Data frames go into `buf` (which must be at least MAX_DATA long).
pub async fn read_frame<R: AsyncRead + Unpin>(r: &mut R, buf: &mut [u8]) -> Result<Frame> {
    let mut hdr = [0u8; 5];
    r.read_exact(&mut hdr).await?;
    let len = u32::from_be_bytes([hdr[1], hdr[2], hdr[3], hdr[4]]) as usize;
    match hdr[0] {
        T_JSON => {
            if len > MAX_JSON {
                return proto("control message too large");
            }
            let mut body = vec![0u8; len];
            r.read_exact(&mut body).await?;
            Ok(Frame::Msg(serde_json::from_slice(&body)?))
        }
        T_DATA => {
            if len == 0 || len > MAX_DATA || len > buf.len() {
                return proto("bad data frame length");
            }
            r.read_exact(&mut buf[..len]).await?;
            Ok(Frame::Data(len))
        }
        T_MEDIA => {
            if len < MEDIA_HDR || len > MAX_MEDIA || len > buf.len() {
                return proto("bad media frame length");
            }
            r.read_exact(&mut buf[..len]).await?;
            Ok(Frame::Media(len))
        }
        t => proto(format!("unknown frame type {t}")),
    }
}

/// Reads a control message (no data frame allowed) with a timeout.
pub async fn read_msg<R: AsyncRead + Unpin>(r: &mut R, secs: u64, what: &'static str) -> Result<Msg> {
    let mut none = [0u8; 0];
    match tokio::time::timeout(Duration::from_secs(secs), read_frame(r, &mut none)).await {
        Err(_) => Err(Error::Timeout(what)),
        Ok(Err(e)) => Err(e),
        Ok(Ok(Frame::Msg(m))) => Ok(m),
        Ok(Ok(Frame::Data(_) | Frame::Media(_))) => proto("unexpected data"),
    }
}

/// Writes one media frame (screen mirroring).
pub async fn write_media<W: AsyncWrite + Unpin>(w: &mut W, kind: u8, flags: u8, pts_us: u64, data: &[u8]) -> Result<()> {
    let len = MEDIA_HDR + data.len();
    if len > MAX_MEDIA {
        return proto("media frame too large");
    }
    let mut hdr = [0u8; 5 + MEDIA_HDR];
    hdr[0] = T_MEDIA;
    hdr[1..5].copy_from_slice(&(len as u32).to_be_bytes());
    hdr[5] = kind;
    hdr[6] = flags;
    hdr[7..15].copy_from_slice(&pts_us.to_be_bytes());
    w.write_all(&hdr).await?;
    w.write_all(data).await?;
    w.flush().await?;
    Ok(())
}
