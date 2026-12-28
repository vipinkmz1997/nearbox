//! Who may talk to Nearbox at all.

use std::net::IpAddr;

/// True for addresses on a local network: private IPv4 (10/8, 172.16/12, 192.168/16),
/// link-local, loopback, IPv6 unique-local, or any address inside one of this machine's own
/// networks (some networks use other ranges). Anything else, such as a stranger reaching the
/// public IPv6 address many PCs have, is refused before a word is exchanged.
pub fn is_local(ip: IpAddr) -> bool {
    is_private(ip) || on_my_network(ip)
}

/// The address is inside a network this machine is on (address and netmask of an interface).
fn on_my_network(ip: IpAddr) -> bool {
    let Ok(ifs) = if_addrs::get_if_addrs() else { return false };
    ifs.iter().any(|i| match (&i.addr, ip) {
        (if_addrs::IfAddr::V4(a), IpAddr::V4(b)) => {
            let m = u32::from(a.netmask);
            m != 0 && (u32::from(a.ip) & m) == (u32::from(b) & m)
        }
        (if_addrs::IfAddr::V6(a), IpAddr::V6(b)) => {
            let m = u128::from(a.netmask);
            m != 0 && (u128::from(a.ip) & m) == (u128::from(b) & m)
        }
        _ => false,
    })
}

fn is_private(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(a) => a.is_private() || a.is_loopback() || a.is_link_local(),
        IpAddr::V6(a) => {
            if let Some(v4) = a.to_ipv4_mapped() {
                return is_private(IpAddr::V4(v4)) || on_my_network(IpAddr::V4(v4));
            }
            let s0 = a.segments()[0];
            a.is_loopback() || (s0 & 0xfe00) == 0xfc00 || (s0 & 0xffc0) == 0xfe80
        }
    }
}

#[cfg(test)]
mod tests {
    use super::is_local;

    #[test]
    fn local_and_public_addresses() {
        for a in ["192.168.1.7", "10.0.2.2", "172.20.1.1", "127.0.0.1", "169.254.3.4", "fe80::1", "fd12::3", "::1", "::ffff:192.168.0.5"] {
            assert!(is_local(a.parse().unwrap()), "{a}");
        }
        for a in ["8.8.8.8", "100.70.1.1", "2001:4860::8888", "::ffff:1.2.3.4"] {
            assert!(!is_local(a.parse().unwrap()), "{a}");
        }
    }
}
