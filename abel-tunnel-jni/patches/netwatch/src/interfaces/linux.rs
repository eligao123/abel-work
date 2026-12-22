//! Linux-specific network interfaces implementations.

use n0_error::{e, stack_error};
use tokio::{
    fs::File,
    io::{AsyncBufReadExt, BufReader},
};

use super::DefaultRouteDetails;
#[cfg(any(target_os = "android", test))]
use std::net::IpAddr;
pub(super) use super::netdev_impl::{get_state, home_router};

#[stack_error(derive, add_meta, from_sources, std_sources)]
#[non_exhaustive]
pub enum Error {
    #[error("IO")]
    Io { source: std::io::Error },
    #[cfg(not(target_os = "android"))]
    #[error("no netlink response")]
    NoResponse {},
    #[cfg(not(target_os = "android"))]
    #[error("interface not found")]
    InterfaceNotFound {},
    #[error("iface field is missing")]
    MissingIfaceField {},
    #[error("destination field is missing")]
    MissingDestinationField {},
    #[error("mask field is missing")]
    MissingMaskField {},
    #[cfg(not(target_os = "android"))]
    #[error("netlink")]
    Netlink {
        source: netlink_proto::Error<netlink_packet_route::RouteNetlinkMessage>,
    },
    #[cfg(not(target_os = "android"))]
    #[error("unexpected netlink message")]
    UnexpectedNetlinkMessage {},
    #[cfg(not(target_os = "android"))]
    #[error("netlink error message: {message:?}")]
    NetlinkErrorMessage {
        message: netlink_packet_core::ErrorMessage,
    },
}

pub async fn default_route() -> Option<DefaultRouteDetails> {
    #[cfg(target_os = "android")]
    {
        android::default_route().await.ok().flatten()
    }

    #[cfg(not(target_os = "android"))]
    {
        // /proc/net/route only contains IPv4 routes. If it finds one, return it.
        // If it returns Ok(None) (no IPv4 default route) or Err (file unreadable),
        // fall through to netlink which checks both IPv4 and IPv6.
        if let Ok(Some(route)) = default_route_proc().await {
            return Some(route);
        }
        sane::default_route().await.ok().flatten()
    }
}

const PROC_NET_ROUTE_PATH: &str = "/proc/net/route";

async fn default_route_proc() -> Result<Option<DefaultRouteDetails>, Error> {
    let file = File::open(PROC_NET_ROUTE_PATH).await?;

    // Explicitly set capacity, this is min(4096, DEFAULT_BUF_SIZE):
    // https://github.com/google/gvisor/issues/5732
    // On a regular Linux kernel you can read the first 128 bytes of /proc/net/route,
    // then come back later to read the next 128 bytes and so on.
    //
    // In Google Cloud Run, where /proc/net/route comes from gVisor, you have to
    // read it all at once. If you read only the first few bytes then the second
    // read returns 0 bytes no matter how much originally appeared to be in the file.
    //
    // At the time of this writing (Mar 2021) Google Cloud Run has eth0 and eth1
    // with a 384 byte /proc/net/route. We allocate a large buffer to ensure we'll
    // read it all in one call.
    let reader = BufReader::with_capacity(8 * 1024, file);
    let mut lines_iter = reader.lines();
    while let Some(line) = lines_iter.next_line().await? {
        if let Some(route) = parse_proc_net_route_line(&line)? {
            return Ok(Some(route));
        }
    }
    Ok(None)
}

fn parse_proc_net_route_line(line: &str) -> Result<Option<DefaultRouteDetails>, Error> {
    const ZERO_ADDR: &str = "00000000";
    if !line.contains(ZERO_ADDR) {
        return Ok(None);
    }
    let mut fields = line.split_ascii_whitespace();
    let iface = fields.next().ok_or_else(|| e!(Error::MissingIfaceField))?;
    let destination = fields
        .next()
        .ok_or_else(|| e!(Error::MissingDestinationField))?;
    let mask = fields.nth(5).ok_or_else(|| e!(Error::MissingMaskField))?;
    if destination == ZERO_ADDR && mask == ZERO_ADDR {
        return Ok(Some(DefaultRouteDetails {
            interface_name: iface.to_string(),
        }));
    }
    Ok(None)
}

#[cfg(any(target_os = "android", test))]
#[derive(Debug, Clone, PartialEq, Eq)]
struct InterfaceCandidate {
    name: String,
    is_up: bool,
    is_loopback: bool,
    has_usable_v4: bool,
    has_usable_v6: bool,
}

#[cfg(any(target_os = "android", test))]
fn is_usable_non_link_local(addr: IpAddr) -> bool {
    match addr {
        IpAddr::V4(ip) => {
            !ip.is_loopback()
                && !ip.is_unspecified()
                && !ip.is_link_local()
                && !ip.is_multicast()
                && !ip.is_broadcast()
        }
        IpAddr::V6(ip) => {
            !ip.is_loopback()
                && !ip.is_unspecified()
                && !ip.is_multicast()
                && !crate::ip::is_link_local(IpAddr::V6(ip))
        }
    }
}

#[cfg(any(target_os = "android", test))]
fn select_active_interface_name(candidates: &[InterfaceCandidate]) -> Option<String> {
    let mut best: Option<(&InterfaceCandidate, u8)> = None;
    for candidate in candidates {
        if !candidate.is_up || candidate.is_loopback || candidate.name == "lo" {
            continue;
        }
        let priority = if candidate.has_usable_v4 || candidate.has_usable_v6 {
            0
        } else {
            1
        };
        match best {
            Some((_, best_priority)) if priority >= best_priority => {}
            _ => best = Some((candidate, priority)),
        }
    }
    best.map(|(candidate, _)| candidate.name.clone())
}

#[cfg(target_os = "android")]
mod android {
    use std::ffi::CStr;
    use std::net::{Ipv4Addr, Ipv6Addr};

    use super::*;

    /// Pick the Android default route without spawning any subprocess.
    ///
    /// First reuse the pure-Rust `/proc/net/route` parser. If SELinux denies
    /// reading that file (or it has no IPv4 default route), fall back to the
    /// in-process `getifaddrs` interface list and select the first active,
    /// non-loopback interface, preferring one with a non-link-local address.
    pub async fn default_route() -> Result<Option<DefaultRouteDetails>, Error> {
        if let Ok(Some(route)) = default_route_proc().await {
            return Ok(Some(route));
        }
        let candidates = enumerate_getifaddrs();
        Ok(select_active_interface_name(&candidates).map(|interface_name| {
            DefaultRouteDetails { interface_name }
        }))
    }

    fn enumerate_getifaddrs() -> Vec<InterfaceCandidate> {
        let mut candidates = Vec::new();
        let mut head: *mut libc::ifaddrs = std::ptr::null_mut();
        // SAFETY: getifaddrs either fails without allocating or returns a
        // linked list released once by freeifaddrs below.
        if unsafe { libc::getifaddrs(&mut head) } != 0 {
            return candidates;
        }
        let mut current = head;
        while !current.is_null() {
            // SAFETY: current is a valid node until freeifaddrs(head).
            let entry = unsafe { &*current };
            if !entry.ifa_name.is_null() {
                // SAFETY: ifa_name is a NUL-terminated string owned by entry.
                let name = unsafe { CStr::from_ptr(entry.ifa_name) }
                    .to_string_lossy()
                    .into_owned();
                let flags = entry.ifa_flags as u32;
                let is_up = flags & (libc::IFF_UP as u32) != 0;
                let is_loopback =
                    flags & (libc::IFF_LOOPBACK as u32) != 0 || name == "lo";
                let mut has_usable_v4 = false;
                let mut has_usable_v6 = false;
                if !entry.ifa_addr.is_null() {
                    // SAFETY: ifa_addr points to a valid sockaddr for its family.
                    let sa = unsafe { &*entry.ifa_addr };
                    if sa.sa_family as i32 == libc::AF_INET {
                        // SAFETY: AF_INET sockaddr can be read as sockaddr_in.
                        let sin = unsafe { &*(entry.ifa_addr as *const libc::sockaddr_in) };
                        let ip = IpAddr::V4(Ipv4Addr::from(sin.sin_addr.s_addr.to_ne_bytes()));
                        has_usable_v4 = is_usable_non_link_local(ip);
                    } else if sa.sa_family as i32 == libc::AF_INET6 {
                        // SAFETY: AF_INET6 sockaddr can be read as sockaddr_in6.
                        let sin6 = unsafe { &*(entry.ifa_addr as *const libc::sockaddr_in6) };
                        let ip = IpAddr::V6(Ipv6Addr::from(sin6.sin6_addr.s6_addr));
                        has_usable_v6 = is_usable_non_link_local(ip);
                    }
                }
                candidates.push(InterfaceCandidate {
                    name,
                    is_up,
                    is_loopback,
                    has_usable_v4,
                    has_usable_v6,
                });
            }
            current = entry.ifa_next;
        }
        // SAFETY: head was returned by getifaddrs and has not been freed yet.
        unsafe { libc::freeifaddrs(head) };
        candidates
    }
}

#[cfg(not(target_os = "android"))]
mod sane {
    use n0_error::e;
    use n0_future::{Either, StreamExt, TryStream};
    use netlink_packet_core::{NLM_F_DUMP, NLM_F_REQUEST, NetlinkMessage};
    use netlink_packet_route::{
        AddressFamily, RouteNetlinkMessage,
        link::{LinkAttribute, LinkMessage},
        route::{RouteAttribute, RouteHeader, RouteMessage, RouteProtocol, RouteScope, RouteType},
    };
    use netlink_sys::protocols::NETLINK_ROUTE;
    use tracing::{Instrument, info_span};

    use super::*;

    type Handle = netlink_proto::ConnectionHandle<RouteNetlinkMessage>;

    macro_rules! try_rtnl {
        ($msg: expr, $message_type:path) => {{
            use netlink_packet_core::NetlinkPayload;
            use netlink_packet_route::RouteNetlinkMessage;

            let (_header, payload) = $msg.into_parts();
            match payload {
                NetlinkPayload::InnerMessage($message_type(msg)) => msg,
                NetlinkPayload::Error(err) => {
                    return Err(e!(Error::NetlinkErrorMessage { message: err }));
                }
                _ => return Err(e!(Error::UnexpectedNetlinkMessage)),
            }
        }};
    }

    pub async fn default_route() -> Result<Option<DefaultRouteDetails>, Error> {
        let (connection, handle, _receiver) =
            netlink_proto::new_connection::<RouteNetlinkMessage>(NETLINK_ROUTE)?;

        let task = tokio::spawn(connection.instrument(info_span!("netlink.conn")));

        let default = default_route_netlink_family(&handle, AddressFamily::Inet).await?;
        let default = match default {
            Some(default) => Some(default),
            None => {
                default_route_netlink_family(&handle, netlink_packet_route::AddressFamily::Inet6)
                    .await?
            }
        };
        task.abort();
        task.await.ok();
        Ok(default.map(|(name, _index)| DefaultRouteDetails {
            interface_name: name,
        }))
    }

    fn get_route(
        handle: Handle,
        message: RouteMessage,
    ) -> impl TryStream<Ok = RouteMessage, Err = Error> {
        let mut req = NetlinkMessage::from(RouteNetlinkMessage::GetRoute(message));
        req.header.flags = NLM_F_REQUEST | NLM_F_DUMP;

        match handle.request(req, netlink_proto::sys::SocketAddr::new(0, 0)) {
            Ok(response) => Either::Left(
                response.map(move |msg| Ok(try_rtnl!(msg, RouteNetlinkMessage::NewRoute))),
            ),
            Err(e) => Either::Right(n0_future::stream::once::<Result<RouteMessage, Error>>(Err(
                e!(Error::Netlink, e),
            ))),
        }
    }

    fn create_route_message(family: netlink_packet_route::AddressFamily) -> RouteMessage {
        let mut message = RouteMessage::default();
        message.header.table = RouteHeader::RT_TABLE_MAIN;
        message.header.protocol = RouteProtocol::Static;
        message.header.scope = RouteScope::Universe;
        message.header.kind = RouteType::Unicast;
        message.header.address_family = family;
        message
    }

    /// Returns the `(name, index)` of the interface for the default route.
    async fn default_route_netlink_family(
        handle: &Handle,
        family: netlink_packet_route::AddressFamily,
    ) -> Result<Option<(String, u32)>, Error> {
        let msg = create_route_message(family);
        let mut routes = get_route(handle.clone(), msg);

        while let Some(route) = routes.try_next().await? {
            let route_attrs = route.attributes;

            if !route_attrs
                .iter()
                .any(|attr| matches!(attr, RouteAttribute::Gateway(_)))
            {
                // A default route has a gateway.
                continue;
            }

            if route.header.destination_prefix_length > 0 {
                // A default route has no destination prefix length because it needs to route all
                // destinations.
                continue;
            }

            let index = route_attrs.iter().find_map(|attr| match attr {
                RouteAttribute::Oif(index) => Some(*index),
                _ => None,
            });

            if let Some(index) = index {
                if index == 0 {
                    continue;
                }
                let name = iface_by_index(handle, index).await?;
                return Ok(Some((name, index)));
            }
        }
        Ok(None)
    }

    fn get_link(
        handle: Handle,
        message: LinkMessage,
    ) -> impl TryStream<Ok = LinkMessage, Err = Error> {
        let mut req = NetlinkMessage::from(RouteNetlinkMessage::GetLink(message));
        req.header.flags = NLM_F_REQUEST;

        match handle.request(req, netlink_proto::sys::SocketAddr::new(0, 0)) {
            Ok(response) => Either::Left(
                response.map(move |msg| Ok(try_rtnl!(msg, RouteNetlinkMessage::NewLink))),
            ),
            Err(e) => Either::Right(n0_future::stream::once::<Result<LinkMessage, Error>>(Err(
                e!(Error::Netlink, e),
            ))),
        }
    }

    fn create_link_get_message(index: u32) -> LinkMessage {
        let mut message = LinkMessage::default();
        message.header.index = index;
        message
    }

    async fn iface_by_index(handle: &Handle, index: u32) -> Result<String, Error> {
        let message = create_link_get_message(index);
        let mut links = get_link(handle.clone(), message);
        let msg = links
            .try_next()
            .await?
            .ok_or_else(|| e!(Error::NoResponse))?;

        for nla in msg.attributes {
            if let LinkAttribute::IfName(name) = nla {
                return Ok(name);
            }
        }
        Err(e!(Error::InterfaceNotFound))
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        #[tokio::test]
        async fn test_default_route_netlink() {
            let route = default_route().await.unwrap();
            // assert!(route.is_some());
            if let Some(route) = route {
                assert!(!route.interface_name.is_empty());
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn test_default_route_proc() {
        let route = default_route_proc().await.unwrap();
        // assert!(route.is_some());
        if let Some(route) = route {
            assert!(!route.interface_name.is_empty());
        }
    }

    #[test]
    fn parses_default_route_from_proc_net_route_line() {
        let header =
            "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT";
        assert!(parse_proc_net_route_line(header).unwrap().is_none());

        let route_line =
            "eth0\t00000000\t0100000A\t0003\t0\t0\t0\t00000000\t0\t0\t0";
        let route = parse_proc_net_route_line(route_line).unwrap().unwrap();
        assert_eq!(route.interface_name, "eth0");
    }

    #[test]
    fn ignores_non_default_and_nonzero_mask_routes() {
        let host_route =
            "eth0\t00000000\t0100000A\t0003\t0\t0\t0\t00FFFFFF\t0\t0\t0";
        assert!(parse_proc_net_route_line(host_route).unwrap().is_none());

        let subnet_route =
            "eth0\t0000A8C0\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0";
        assert!(parse_proc_net_route_line(subnet_route).unwrap().is_none());
    }

    #[test]
    fn rejects_truncated_proc_net_route_line_without_mask() {
        let truncated = "eth0\t00000000\t0100000A\t0003\t0";
        assert!(parse_proc_net_route_line(truncated).is_err());
    }

    #[test]
    fn classifies_non_link_local_addresses() {
        assert!(is_usable_non_link_local("10.0.2.15".parse().unwrap()));
        assert!(!is_usable_non_link_local("169.254.1.1".parse().unwrap()));
        assert!(!is_usable_non_link_local("127.0.0.1".parse().unwrap()));
        assert!(!is_usable_non_link_local("0.0.0.0".parse().unwrap()));
        assert!(is_usable_non_link_local("2001:db8::1".parse().unwrap()));
        assert!(!is_usable_non_link_local("fe80::1".parse().unwrap()));
        assert!(!is_usable_non_link_local("::1".parse().unwrap()));
    }

    fn candidate(
        name: &str,
        is_up: bool,
        is_loopback: bool,
        has_usable_v4: bool,
        has_usable_v6: bool,
    ) -> InterfaceCandidate {
        InterfaceCandidate {
            name: name.to_string(),
            is_up,
            is_loopback,
            has_usable_v4,
            has_usable_v6,
        }
    }

    #[test]
    fn selects_first_active_interface_with_non_link_local_address() {
        let candidates = vec![
            candidate("eth0", false, false, true, false),
            candidate("lo", true, true, true, true),
            candidate("dummy0", true, false, false, false),
            candidate("wlan0", true, false, true, false),
            candidate("rmnet0", true, false, true, false),
        ];
        assert_eq!(
            select_active_interface_name(&candidates).as_deref(),
            Some("wlan0")
        );
    }

    #[test]
    fn prefers_usable_v6_interface_over_link_local_only_interface() {
        let candidates = vec![
            candidate("rmnet0", true, false, false, false),
            candidate("wlan0", true, false, false, true),
        ];
        assert_eq!(
            select_active_interface_name(&candidates).as_deref(),
            Some("wlan0")
        );
    }

    #[test]
    fn falls_back_to_first_up_non_loopback_interface() {
        let candidates = vec![
            candidate("lo", true, true, true, true),
            candidate("down0", false, false, true, false),
            candidate("tun0", true, false, false, false),
            candidate("eth0", true, false, false, false),
        ];
        assert_eq!(
            select_active_interface_name(&candidates).as_deref(),
            Some("tun0")
        );
    }

    #[test]
    fn returns_none_when_no_active_non_loopback_interface_exists() {
        let candidates = vec![
            candidate("lo", true, true, true, true),
            candidate("down0", false, false, true, false),
        ];
        assert_eq!(select_active_interface_name(&candidates), None);
        assert_eq!(select_active_interface_name(&[]), None);
    }
}
