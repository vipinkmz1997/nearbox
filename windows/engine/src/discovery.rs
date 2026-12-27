//! UDP discovery (protocol section 3).

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use socket2::{Domain, Protocol, Socket, Type};
use tokio::net::UdpSocket;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::{DevType, Event, EventTx, LocalInfo, Shared, MULTICAST_GROUP};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Announce {
    pub nb: u32,
    pub t: String,
    pub id: String,
    pub name: String,
    pub dev: String,
    pub port: u16,
    #[serde(default)]
    pub q: bool,
    /// A room this device is broadcasting (0.4.0): anyone nearby can open it in a browser.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub room: Option<RoomAd>,
    /// Accepts gesture sharing.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub g: bool,
}

/// A broadcast room as announced: name, web port, access token and file count.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct RoomAd {
    pub n: String,
    pub p: u16,
    pub t: String,
    #[serde(default)]
    pub c: u64,
}

impl RoomAd {
    /// The room's page on a device at `ip`.
    pub fn url(&self, ip: &str) -> String {
        format!("http://{ip}:{}/r/{}/", self.p, self.t)
    }
    fn clean(mut self) -> Option<RoomAd> {
        if self.p == 0 || self.t.len() != 32 || !self.t.chars().all(|c| c.is_ascii_hexdigit()) {
            return None;
        }
        self.n = self.n.chars().filter(|c| !c.is_control()).take(60).collect();
        Some(self)
    }
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub dev: DevType,
    pub ip: String,
    pub port: u16,
    pub room: Option<RoomAd>,
    /// The device accepts gesture sharing.
    pub gesture: bool,
}

pub const PEER_TTL: Duration = Duration::from_secs(7);
pub const INTERVAL: Duration = Duration::from_secs(2);

pub struct Discovery {
    shutdown: CancellationToken,
    poke: mpsc::UnboundedSender<SocketAddr>,
}

impl Discovery {
    /// Send our announce directly to an address (learned from a QR code or typed).
    pub fn announce_to(&self, addr: SocketAddr) {
        let _ = self.poke.send(addr);
    }
    pub fn stop(&self) {
        self.shutdown.cancel();
    }
}

impl Drop for Discovery {
    fn drop(&mut self) {
        self.shutdown.cancel();
    }
}

fn socket(udp_port: u16) -> std::io::Result<std::net::UdpSocket> {
    let s = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    s.set_reuse_address(true)?;
    #[cfg(all(unix, not(target_os = "solaris")))]
    let _ = s.set_reuse_port(true);
    s.set_broadcast(true)?;
    s.set_multicast_loop_v4(true)?;
    s.set_multicast_ttl_v4(1)?;
    s.bind(&SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, udp_port)).into())?;
    s.set_nonblocking(true)?;
    Ok(s.into())
}

/// IPv4 addresses of this machine's non-loopback interfaces, with broadcast addresses.
pub fn local_ipv4() -> Vec<(Ipv4Addr, Option<Ipv4Addr>)> {
    let mut v = Vec::new();
    if let Ok(ifs) = if_addrs::get_if_addrs() {
        for i in ifs {
            if i.is_loopback() {
                continue;
            }
            if let if_addrs::IfAddr::V4(a) = i.addr {
                v.push((a.ip, a.broadcast));
            }
        }
    }
    v
}

fn join_all(sock: &std::net::UdpSocket) {
    let _ = sock.join_multicast_v4(&MULTICAST_GROUP, &Ipv4Addr::UNSPECIFIED);
    for (ip, _) in local_ipv4() {
        let _ = sock.join_multicast_v4(&MULTICAST_GROUP, &ip);
    }
}

/// Runs discovery until stopped. `port` is our current TCP receive port (0 = not receiving).
pub fn start(
    my_id: String,
    local: Shared<LocalInfo>,
    port: Arc<AtomicU16>,
    udp_port: u16,
    tx: EventTx,
) -> std::io::Result<Discovery> {
    let std_sock = socket(udp_port)?;
    join_all(&std_sock);
    let sock = Arc::new(UdpSocket::from_std(std_sock)?);
    let shutdown = CancellationToken::new();
    let (poke_tx, mut poke_rx) = mpsc::unbounded_channel::<SocketAddr>();
    let sd = shutdown.clone();

    let my_id2 = my_id.clone();
    let make = move |q: bool| -> Vec<u8> {
        let l = local.read().unwrap();
        let a = Announce {
            nb: 1,
            t: "announce".into(),
            id: my_id.clone(),
            name: l.name.clone(),
            dev: l.dev.as_str().into(),
            port: port.load(Ordering::Relaxed),
            q,
            room: l.room.clone(),
            g: l.gesture,
        };
        serde_json::to_vec(&a).unwrap_or_default()
    };

    tokio::spawn(async move {
        let mut peers: HashMap<String, (Peer, Instant)> = HashMap::new();
        let mut last_sent: Vec<Peer> = Vec::new();
        let mut ticker = tokio::time::interval(INTERVAL);
        let mut rejoin = tokio::time::interval(Duration::from_secs(10));
        let mut buf = vec![0u8; 2048];
        let mut first = true;
        let targets = |udp_port: u16| -> Vec<SocketAddr> {
            let mut t = vec![
                SocketAddr::V4(SocketAddrV4::new(MULTICAST_GROUP, udp_port)),
                SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::BROADCAST, udp_port)),
            ];
            for (_, b) in local_ipv4() {
                if let Some(b) = b {
                    t.push(SocketAddr::V4(SocketAddrV4::new(b, udp_port)));
                }
            }
            t
        };
        loop {
            tokio::select! {
                _ = sd.cancelled() => break,
                _ = ticker.tick() => {
                    let pkt = make(first);
                    first = false;
                    for t in targets(udp_port) {
                        let _ = sock.send_to(&pkt, t).await;
                    }
                    let now = Instant::now();
                    peers.retain(|_, (_, seen)| now.duration_since(*seen) < PEER_TTL);
                }
                _ = rejoin.tick() => {
                    // Interfaces come and go (hotspots); joining again is harmless.
                    for (ip, _) in local_ipv4() { let _ = sock.join_multicast_v4(MULTICAST_GROUP, ip); }
                }
                Some(addr) = poke_rx.recv() => {
                    let _ = sock.send_to(&make(true), SocketAddr::new(addr.ip(), udp_port)).await;
                }
                r = sock.recv_from(&mut buf) => {
                    let Ok((n, from)) = r else { continue };
                    let Ok(a) = serde_json::from_slice::<Announce>(&buf[..n]) else { continue };
                    if a.nb != 1 || a.t != "announce" || a.id == my_id2 || a.id.len() != 64 {
                        continue;
                    }
                    let IpAddr::V4(ip) = from.ip() else { continue };
                    if a.q {
                        let _ = sock.send_to(&make(false), SocketAddr::new(from.ip(), udp_port)).await;
                    }
                    let name: String = a.name.chars().filter(|c| !c.is_control()).take(64).collect();
                    let peer = Peer { id: a.id.clone(), name, dev: DevType::parse(&a.dev), ip: ip.to_string(), port: a.port, room: a.room.and_then(RoomAd::clean), gesture: a.g };
                    peers.insert(a.id, (peer, Instant::now()));
                }
            }
            let mut list: Vec<Peer> = peers.values().map(|(p, _)| p.clone()).collect();
            list.sort_by(|a, b| a.name.cmp(&b.name).then(a.id.cmp(&b.id)));
            if list != last_sent {
                last_sent = list.clone();
                if tx.send(Event::Peers(list)).is_err() {
                    break;
                }
            }
        }
    });
    Ok(Discovery { shutdown, poke: poke_tx })
}
