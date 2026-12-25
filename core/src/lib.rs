use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Result};
use boringtun::noise::errors::WireGuardError;
use boringtun::noise::{Tunn, TunnResult};
use boringtun::x25519::{PublicKey, StaticSecret};
use jni::objects::{JByteArray, JClass, JLongArray, JString};
use jni::sys::{jboolean, jint, jlong, jlongArray, jstring};
use jni::EnvUnowned;

mod dns;
mod masque;

/// How long a handshake restarted after session expiry gets a reply before
/// the path is treated as dead and handed back to the service to reconnect.
const WIREGUARD_RECOVERY_TIMEOUT: Duration = Duration::from_secs(30);

/// How long a handshake initiation may go unanswered before the path is
/// treated as dead. boringtun retries every 5 s, so 15 s covers three tries;
/// its own give-up timer is 90 s, which leaves the app showing a connected
/// tunnel that carries nothing for over two minutes.
const WIREGUARD_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);

/// Packets handled per poll wakeup before yielding back to `poll`.
///
/// Reading a single datagram per wakeup caps throughput at one packet per
/// loop iteration. Draining a bounded batch keeps latency low for interactive
/// traffic while letting bulk transfers use the socket buffers.
const DRAIN_BATCH: usize = 64;

/// WireGuard message types that prove a peer holds the current session keys.
/// A handshake initiation (1) or cookie reply (3) arrives without one.
const WIREGUARD_HANDSHAKE_INIT: u8 = 1;
const WIREGUARD_HANDSHAKE_RESPONSE: u8 = 2;
const WIREGUARD_COOKIE_REPLY: u8 = 3;
const WIREGUARD_DATA: u8 = 4;

/// Must match `VpnService.Builder.setMtu` in `LintasVpnService`.
const TUN_MTU: usize = 1280;

/// WireGuard pads transport messages to a multiple of 16 bytes, up to the
/// interface MTU. boringtun leaves this to the caller; the official Rust
/// implementation does the same padding in its TUN worker. The receiver trims
/// the padding using the inner IP length, so this only hides size classes and
/// does not change what reaches the peer.
fn padded_transport_len(len: usize, mtu: usize) -> usize {
    if len >= mtu {
        return len;
    }
    ((len + 15) & !15).min(mtu)
}

/// Reads the peer address out of a `recvfrom` result.
fn socket_endpoint(storage: &libc::sockaddr_storage) -> Option<SocketAddr> {
    match storage.ss_family as libc::c_int {
        libc::AF_INET => {
            // `s_addr` is network byte order; reading its bytes directly keeps
            // this independent of the host byte order.
            let address = unsafe { &*(storage as *const _ as *const libc::sockaddr_in) };
            Some(SocketAddr::V4(SocketAddrV4::new(
                Ipv4Addr::from(address.sin_addr.s_addr.to_ne_bytes()),
                u16::from_be(address.sin_port),
            )))
        }
        libc::AF_INET6 => {
            let address = unsafe { &*(storage as *const _ as *const libc::sockaddr_in6) };
            let ip = Ipv6Addr::from(address.sin6_addr.s6_addr);
            let port = u16::from_be(address.sin6_port);
            // A dual-stack Android socket reports IPv4 peers as v4-mapped
            // IPv6. Treat them as IPv4 so endpoint roaming and cookie keys
            // match the address this client sends to.
            Some(match ip.to_ipv4_mapped() {
                Some(ipv4) => SocketAddr::V4(SocketAddrV4::new(ipv4, port)),
                None => SocketAddr::V6(SocketAddrV6::new(
                    ip,
                    port,
                    address.sin6_flowinfo,
                    address.sin6_scope_id,
                )),
            })
        }
        _ => None,
    }
}

/// Adopts a peer's new source address after an authenticated packet, as
/// WireGuard peers may roam between addresses. Keep the socket family; sending
/// an IPv6 destination through an IPv4 socket would only fail later.
fn adopt_endpoint(peer: &mut SocketAddr, source: Option<SocketAddr>) {
    if let Some(source) = source {
        if source.is_ipv4() == peer.is_ipv4() {
            *peer = source;
        }
    }
}

/// How often the DNS cache is swept and asked for refresh queries. One second
/// is far below the shortest refresh window, so a name is never refreshed late
/// because this tick missed it.
const REFRESH_TICK: Duration = Duration::from_secs(1);

/// Tracks the window a restarted handshake has to succeed.
///
/// boringtun reports `ConnectionExpired` once a session is older than
/// `REJECT_AFTER_TIME * 3`, then refuses to make progress: every later timer
/// tick returns the same error and its own retry logic is bypassed. The first
/// report restarts the handshake, which puts boringtun back in charge of
/// retransmissions. This deadline is the fallback for when no initiation could
/// be sent at all; a sent initiation is covered by `HandshakeWatch`, which
/// fires earlier.
struct RecoveryDeadline {
    deadline: Option<Instant>,
}

impl RecoveryDeadline {
    fn new() -> Self {
        Self { deadline: None }
    }

    /// Starts the window on the first expiry. Returns true only then; once the
    /// handshake restarts, boringtun retransmits it on its own schedule.
    fn arm(&mut self, now: Instant) -> bool {
        if self.deadline.is_some() {
            return false;
        }
        self.deadline = Some(now + WIREGUARD_RECOVERY_TIMEOUT);
        true
    }

    fn clear(&mut self) {
        self.deadline = None;
    }

    fn expired(&self, now: Instant) -> bool {
        matches!(self.deadline, Some(deadline) if now >= deadline)
    }
}

/// Watches handshake initiations sent after the tunnel was established.
///
/// boringtun retries a handshake for `REKEY_ATTEMPT_TIME` (90 s) before it
/// reports `ConnectionExpired`, so a path that dies mid-session leaves the UI
/// showing a connected tunnel for over two minutes. An initiation that gets no
/// response within `WIREGUARD_HANDSHAKE_TIMEOUT` is a stronger and faster
/// signal: the peer either cannot be reached at all or cannot complete a
/// handshake, and either way the service should reconnect.
struct HandshakeWatch {
    /// First unanswered initiation since the last response.
    since: Option<Instant>,
}

impl HandshakeWatch {
    fn new() -> Self {
        Self { since: None }
    }

    /// Arms on the first initiation of a round; later retransmissions keep the
    /// original deadline instead of pushing it forward every 5 s.
    fn observe_tx(&mut self, packet: &[u8], now: Instant) {
        if packet.first() == Some(&WIREGUARD_HANDSHAKE_INIT) && self.since.is_none() {
            self.since = Some(now);
        }
    }

    /// A handshake response proves the peer answered the initiation.
    fn observe_rx(&mut self, packet: &[u8]) {
        if packet.first() == Some(&WIREGUARD_HANDSHAKE_RESPONSE) {
            self.since = None;
        }
    }

    fn expired(&self, now: Instant) -> bool {
        matches!(self.since, Some(at) if now.duration_since(at) >= WIREGUARD_HANDSHAKE_TIMEOUT)
    }
}

pub(crate) struct Stats {
    pub(crate) packets: AtomicU64,
    pub(crate) bytes: AtomicU64,
    pub(crate) rx_bytes: AtomicU64,
    pub(crate) net_rx_packets: AtomicU64,
    pub(crate) net_tx_packets: AtomicU64,
    /// Packets thrown away because the TUN was not writable when the transport
    /// had one ready. This is real loss, chosen over parking the loop.
    pub(crate) dropped_rx: AtomicU64,
    /// Times the loop stopped reading the TUN because the QUIC send queue was
    /// full. No packet is lost here: it stays in the kernel queue while the
    /// TUN is removed from the poll set, which is what applies back-pressure.
    pub(crate) tx_deferred: AtomicU64,
    /// Highest packet count seen arriving on the tunnel socket in one loop
    /// iteration. A large value means the socket buffer is acting as a queue,
    /// which is what makes latency grow under load.
    pub(crate) net_rx_burst: AtomicU64,
    /// quiche's smoothed RTT for the active path, in milliseconds. A rising
    /// value is a path problem, not an application one.
    pub(crate) rtt_ms: AtomicU64,
    /// Congestion window of the active path, in bytes. A collapsed window
    /// explains throughput that stays low after a loss burst.
    pub(crate) cwnd_bytes: AtomicU64,
    /// QUIC packets the connection gave up on, and packets it had to send
    /// again. Both climbing means the path is dropping data.
    pub(crate) lost_packets: AtomicU64,
    pub(crate) retrans_packets: AtomicU64,
    /// Set once the transport itself is up: a first authenticated WireGuard
    /// packet, or an accepted MASQUE CONNECT-IP request. Receiving any UDP
    /// packet is not enough, since that includes handshake replies.
    pub(crate) established: AtomicBool,
    /// Queries the DNS cache answered without leaving the device.
    pub(crate) dns_hits: AtomicU64,
    /// Names currently in the DNS cache.
    pub(crate) dns_entries: AtomicU64,
    /// Background refreshes the DNS cache has sent.
    pub(crate) dns_refreshes: AtomicU64,
    /// Outgoing datagrams the kernel refused (EAGAIN/ENOBUFS). Each one is a
    /// packet the peer has to recover, so a climbing value explains loss that
    /// the application counters do not show.
    pub(crate) udp_send_errors: AtomicU64,
    /// Packets the transport refused before they reached the wire: invalid IP
    /// versions, expired TTL, or a datagram the send queue would not take.
    pub(crate) tx_invalid: AtomicU64,
    /// Inbound datagrams that did not parse as a valid packet for this flow.
    pub(crate) rx_invalid: AtomicU64,
}

impl Stats {
    fn new() -> Self {
        Self {
            packets: AtomicU64::new(0),
            bytes: AtomicU64::new(0),
            rx_bytes: AtomicU64::new(0),
            net_rx_packets: AtomicU64::new(0),
            net_tx_packets: AtomicU64::new(0),
            dropped_rx: AtomicU64::new(0),
            tx_deferred: AtomicU64::new(0),
            net_rx_burst: AtomicU64::new(0),
            rtt_ms: AtomicU64::new(0),
            cwnd_bytes: AtomicU64::new(0),
            lost_packets: AtomicU64::new(0),
            retrans_packets: AtomicU64::new(0),
            established: AtomicBool::new(false),
            dns_hits: AtomicU64::new(0),
            dns_entries: AtomicU64::new(0),
            dns_refreshes: AtomicU64::new(0),
            udp_send_errors: AtomicU64::new(0),
            tx_invalid: AtomicU64::new(0),
            rx_invalid: AtomicU64::new(0),
        }
    }

    fn publish_dns(&self, cache: &dns::DnsCache) {
        self.dns_hits.store(cache.hits(), Ordering::Relaxed);
        self.dns_entries.store(cache.entries(), Ordering::Relaxed);
        self.dns_refreshes
            .store(cache.refresh_count(), Ordering::Relaxed);
    }
}

struct Handle {
    stop: Arc<AtomicBool>,
    stats: Arc<Stats>,
    alive: Arc<AtomicBool>,
    last_error: Arc<Mutex<Option<String>>>,
    thread: Option<JoinHandle<()>>,
}

impl Handle {
    /// Signals the transport thread to stop, waits for it to exit, and then
    /// releases the handle. The Java side must treat the handle as invalid
    /// after `stop` returns.
    fn shutdown(mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
        self.alive.store(false, Ordering::Relaxed);
    }
}

/// Puts a socket owned by the Java side into non-blocking mode.
///
/// The loops run on one thread, and every blocking `recv`/`sendto` they enter
/// is a place where `stop` and the transport timers cannot run. Non-blocking
/// fds turn "no data" into EAGAIN, which the loops already treat as the end of
/// a batch.
pub(crate) fn set_nonblocking(fd: i32) {
    unsafe {
        let flags = libc::fcntl(fd, libc::F_GETFL);
        if flags >= 0 {
            libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK);
        }
    }
}

fn wireguard_loop(
    tun_fd: i32,
    udp_fd: i32,
    mut tunn: Tunn,
    reserved: [u8; 3],
    mut peer: SocketAddr,
    stop: Arc<AtomicBool>,
    stats: Arc<Stats>,
    dns: Arc<Mutex<dns::DnsCache>>,
) -> Result<()> {
    let mut tun_buf = vec![0u8; 65_536];
    let mut udp_buf = vec![0u8; 65_536];
    let mut out = vec![0u8; 65_536 + 64];
    let mut last_refresh = Instant::now();

    // Both fds are shared with the Java VpnService, which only closes them.
    // Non-blocking mode is what lets a batch stop on EAGAIN instead of
    // parking this thread, where `stop` and the timers could not run.
    set_nonblocking(tun_fd);
    set_nonblocking(udp_fd);

    let mut poll_fds = [
        libc::pollfd {
            fd: tun_fd,
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: udp_fd,
            events: libc::POLLIN,
            revents: 0,
        },
    ];

    // Set when boringtun reports the session as expired. The tunnel is no
    // longer usable, so a fresh handshake is started and the path is given
    // WIREGUARD_RECOVERY_TIMEOUT to answer before the service reconnects.
    let mut recovery = RecoveryDeadline::new();
    // A handshake that goes unanswered after the tunnel was up is the fastest
    // proof that the path is dead; boringtun would keep retrying for 90 s.
    let mut handshake = HandshakeWatch::new();

    while !stop.load(Ordering::Relaxed) {
        poll_fds[0].revents = 0;
        poll_fds[1].revents = 0;
        let ready = unsafe { libc::poll(poll_fds.as_mut_ptr(), 2, 250) };

        if ready < 0 {
            let errno = std::io::Error::last_os_error();
            if errno.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            bail!("poll failed: {errno}");
        }

        if ready > 0 {
            if poll_fds[0].revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                bail!("tun device closed");
            }
            if poll_fds[1].revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                bail!("udp socket closed");
            }

            // Serve the tunnel socket first. Its datagrams carry handshake
            // responses and the peer's data; processing a batch of TUN packets
            // first would delay both by a whole batch.
            if poll_fds[1].revents & libc::POLLIN != 0 {
                let mut burst = 0u64;
                for _ in 0..DRAIN_BATCH {
                    let mut source_storage: libc::sockaddr_storage =
                        unsafe { std::mem::zeroed() };
                    let mut source_len =
                        std::mem::size_of::<libc::sockaddr_storage>() as libc::socklen_t;
                    let read = unsafe {
                        libc::recvfrom(
                            udp_fd,
                            udp_buf.as_mut_ptr() as *mut libc::c_void,
                            udp_buf.len(),
                            0,
                            &mut source_storage as *mut _ as *mut libc::sockaddr,
                            &mut source_len,
                        )
                    };
                    if read <= 0 {
                        break;
                    }
                    // The source matters twice: boringtun needs it to answer a
                    // handshake flood with a cookie instead of dropping the
                    // handshake, and an authenticated packet may reveal that
                    // the peer has roamed to a new address.
                    let source = socket_endpoint(&source_storage);
                    let source_ip = source.map(|address| address.ip());
                    burst += 1;
                    stats.net_rx_packets.fetch_add(1, Ordering::Relaxed);
                    strip_client_id(&mut udp_buf[..read as usize]);

                    // Only a handshake response or a data packet proves the
                    // peer holds the session keys. A handshake initiation or
                    // cookie reply can also arrive here without a live session.
                    let authenticated_datagram =
                        matches!(udp_buf[0], WIREGUARD_HANDSHAKE_RESPONSE | WIREGUARD_DATA);
                    let mut first_result = true;
                    let mut datagram: &[u8] = &udp_buf[..read as usize];
                    loop {
                        match tunn.decapsulate(source_ip, datagram, &mut out) {
                            TunnResult::Done => {
                                // A data-typed datagram with an empty payload is
                                // an authenticated keepalive. A Done after a
                                // queued flush carries no such proof.
                                if first_result && authenticated_datagram {
                                    stats.established.store(true, Ordering::Relaxed);
                                    recovery.clear();
                                    handshake.observe_rx(&udp_buf[..read as usize]);
                                    adopt_endpoint(&mut peer, source);
                                }
                                break;
                            }
                            TunnResult::Err(_) => break,
                            TunnResult::WriteToNetwork(packet) => {
                                if first_result && authenticated_datagram {
                                    stats.established.store(true, Ordering::Relaxed);
                                    recovery.clear();
                                    handshake.observe_rx(&udp_buf[..read as usize]);
                                    adopt_endpoint(&mut peer, source);
                                }
                                // A handshake response or cookie is an answer
                                // to the datagram just received, so it must go
                                // back to that source even before the endpoint
                                // is trusted. Keepalives and queued packets go
                                // to the current peer.
                                let reply_to_source = first_result
                                    && matches!(
                                        packet.first(),
                                        Some(&WIREGUARD_HANDSHAKE_RESPONSE)
                                            | Some(&WIREGUARD_COOKIE_REPLY)
                                    );
                                let destination = if reply_to_source {
                                    source.unwrap_or(peer)
                                } else {
                                    peer
                                };
                                inject_client_id(packet, reserved);
                                udp_send(udp_fd, packet, destination, &stats, &mut handshake);
                                datagram = &[];
                                first_result = false;
                            }
                            TunnResult::WriteToTunnelV4(packet, _) => {
                                // The datagram was decrypted, so the session is
                                // live no matter what type carried it.
                                stats.established.store(true, Ordering::Relaxed);
                                recovery.clear();
                                adopt_endpoint(&mut peer, source);
                                if dns::is_dns_response(packet)
                                    && consume_dns_inbound(&dns, &stats, packet)
                                {
                                    datagram = &[];
                                    first_result = false;
                                    continue;
                                }
                                tun_write(tun_fd, packet, &stats);
                                datagram = &[];
                                first_result = false;
                            }
                            TunnResult::WriteToTunnelV6(packet, _) => {
                                stats.established.store(true, Ordering::Relaxed);
                                recovery.clear();
                                adopt_endpoint(&mut peer, source);
                                if dns::is_dns_response(packet)
                                    && consume_dns_inbound(&dns, &stats, packet)
                                {
                                    datagram = &[];
                                    first_result = false;
                                    continue;
                                }
                                tun_write(tun_fd, packet, &stats);
                                datagram = &[];
                                first_result = false;
                            }
                        }
                    }
                }
                stats.net_rx_burst.fetch_max(burst, Ordering::Relaxed);
            }

            if poll_fds[0].revents & libc::POLLIN != 0 {
                // Non-blocking reads stop on EAGAIN, which is the end of the
                // batch; the previous fd was blocking, so this loop needed a
                // poll() before every read to avoid parking the thread.
                for _ in 0..DRAIN_BATCH {
                    let read = unsafe {
                        libc::read(
                            tun_fd,
                            tun_buf.as_mut_ptr() as *mut libc::c_void,
                            tun_buf.len(),
                        )
                    };
                    if read <= 0 {
                        break;
                    }
                    let packet_len = read as usize;
                    let packet = &tun_buf[..packet_len];

                    // A DNS answer the cache still holds is written straight
                    // back to the TUN: it never leaves the device, so it costs
                    // neither the resolver's latency nor a trip through WARP.
                    // The cheap packet check keeps this off the bulk path: the
                    // cache is only consulted for UDP port 53.
                    let cached = if dns::is_dns_query(packet) {
                        let mut cache = dns.lock().unwrap();
                        let reply = cache.intercept_outbound(packet, Instant::now());
                        if reply.is_some() {
                            stats.publish_dns(&cache);
                        }
                        reply
                    } else {
                        None
                    };
                    if let Some(reply) = cached {
                        tun_write(tun_fd, &reply, &stats);
                        continue;
                    }

                    let send_len = padded_transport_len(packet_len, TUN_MTU);
                    if send_len > packet_len {
                        tun_buf[packet_len..send_len].fill(0);
                    }
                    match tunn.encapsulate(&tun_buf[..send_len], &mut out) {
                        TunnResult::WriteToNetwork(packet) => {
                            stats.packets.fetch_add(1, Ordering::Relaxed);
                            stats.bytes.fetch_add(packet_len as u64, Ordering::Relaxed);
                            inject_client_id(packet, reserved);
                            udp_send(udp_fd, packet, peer, &stats, &mut handshake);
                        }
                        TunnResult::WriteToTunnelV4(packet, _) => {
                            tun_write(tun_fd, packet, &stats);
                        }
                        TunnResult::WriteToTunnelV6(packet, _) => {
                            tun_write(tun_fd, packet, &stats);
                        }
                        TunnResult::Err(error) => {
                            stats.tx_invalid.fetch_add(1, Ordering::Relaxed);
                            logcat(&format!("wireguard: encapsulate failed {error:?}"));
                        }
                        _ => {}
                    }
                }
            }
        }

        match tunn.update_timers(&mut out) {
            TunnResult::WriteToNetwork(packet) => {
                inject_client_id(packet, reserved);
                udp_send(udp_fd, packet, peer, &stats, &mut handshake);
            }
            TunnResult::WriteToTunnelV4(packet, _) => {
                tun_write(tun_fd, packet, &stats);
            }
            TunnResult::WriteToTunnelV6(packet, _) => {
                tun_write(tun_fd, packet, &stats);
            }
            TunnResult::Err(WireGuardError::ConnectionExpired) => {
                // boringtun zeroes every session once REJECT_AFTER_TIME * 3
                // has passed without a handshake and then refuses to make
                // progress. Restart one, which puts boringtun back in charge of
                // retransmissions, and let the deadline below decide whether the
                // path is actually dead instead of silently staying up.
                if recovery.arm(Instant::now()) {
                    logcat("wireguard: session expired; restarting handshake");
                    match tunn.format_handshake_initiation(&mut out, true) {
                        TunnResult::WriteToNetwork(packet) => {
                            inject_client_id(packet, reserved);
                            udp_send(udp_fd, packet, peer, &stats, &mut handshake);
                        }
                        TunnResult::Err(error) => {
                            return Err(anyhow!("wireguard handshake restart failed: {error:?}"));
                        }
                        _ => {}
                    }
                }
            }
            TunnResult::Err(error) => {
                logcat(&format!("wireguard: timer error {error:?}"));
            }
            TunnResult::Done => {}
        }

        if recovery.expired(Instant::now()) {
            bail!(
                "WireGuard session expired and the handshake got no reply for {}s",
                WIREGUARD_RECOVERY_TIMEOUT.as_secs()
            );
        }

        // A handshake sent while the tunnel was up and still unanswered after
        // three retransmissions means the peer is unreachable or cannot
        // complete the handshake. Waiting for boringtun's 90 s retry window
        // would leave the UI connected with no working path.
        if stats.established.load(Ordering::Relaxed) && handshake.expired(Instant::now()) {
            bail!(
                "WireGuard handshake got no reply for {}s",
                WIREGUARD_HANDSHAKE_TIMEOUT.as_secs()
            );
        }

        // Refresh names before their TTL runs out, so the next lookup for a
        // name this app already used is answered instantly.
        if last_refresh.elapsed() >= REFRESH_TICK {
            last_refresh = Instant::now();
            let now = Instant::now();
            let queries = {
                let mut cache = dns.lock().unwrap();
                cache.expire(now);
                let queries = cache.maybe_refresh(now);
                stats.publish_dns(&cache);
                queries
            };
            for mut query in queries {
                let padded = padded_transport_len(query.len(), TUN_MTU);
                query.resize(padded, 0);
                match tunn.encapsulate(&query, &mut out) {
                    TunnResult::WriteToNetwork(packet) => {
                        inject_client_id(packet, reserved);
                        udp_send(udp_fd, packet, peer, &stats, &mut handshake);
                    }
                    TunnResult::Err(error) => {
                        // A refresh query is best effort; the next lookup falls
                        // back to the network instead of losing anything.
                        logcat(&format!("dns: refresh encrypt failed {error:?}"));
                    }
                    _ => {}
                }
            }
        }
    }

    Ok(())
}

fn udp_send(
    fd: i32,
    packet: &[u8],
    peer: SocketAddr,
    stats: &Stats,
    handshake: &mut HandshakeWatch,
) {
    // The service owns the first-connect timeout, so only a handshake sent
    // after the tunnel was up can mean "this path just died".
    if stats.established.load(Ordering::Relaxed) {
        handshake.observe_tx(packet, Instant::now());
    }
    let sent = match peer {
        SocketAddr::V4(address) => {
            let sockaddr = libc::sockaddr_in {
                sin_family: libc::AF_INET as libc::sa_family_t,
                sin_port: address.port().to_be(),
                sin_addr: libc::in_addr {
                    s_addr: u32::from_ne_bytes(address.ip().octets()),
                },
                sin_zero: [0; 8],
            };
            unsafe {
                libc::sendto(
                    fd,
                    packet.as_ptr() as *const libc::c_void,
                    packet.len(),
                    0,
                    &sockaddr as *const libc::sockaddr_in as *const libc::sockaddr,
                    std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
                )
            }
        }
        SocketAddr::V6(address) => {
            let sockaddr = libc::sockaddr_in6 {
                sin6_family: libc::AF_INET6 as libc::sa_family_t,
                sin6_port: address.port().to_be(),
                sin6_flowinfo: 0,
                sin6_addr: libc::in6_addr {
                    s6_addr: address.ip().octets(),
                },
                sin6_scope_id: 0,
            };
            unsafe {
                libc::sendto(
                    fd,
                    packet.as_ptr() as *const libc::c_void,
                    packet.len(),
                    0,
                    &sockaddr as *const libc::sockaddr_in6 as *const libc::sockaddr,
                    std::mem::size_of::<libc::sockaddr_in6>() as libc::socklen_t,
                )
            }
        }
    };
    if sent > 0 {
        stats.net_tx_packets.fetch_add(1, Ordering::Relaxed);
    } else if sent < 0 {
        // ENOBUFS/EAGAIN here is a packet the peer must recover. Counting it
        // is the only way to tell "the path is slow" from "we are dropping".
        stats.udp_send_errors.fetch_add(1, Ordering::Relaxed);
    }
}

fn consume_dns_inbound(dns: &Arc<Mutex<dns::DnsCache>>, stats: &Stats, packet: &[u8]) -> bool {
    let mut cache = dns.lock().unwrap();
    let consumed = cache.observe_inbound(packet, Instant::now());
    if consumed {
        stats.publish_dns(&cache);
    }
    consumed
}

fn tun_write(fd: i32, packet: &[u8], stats: &Stats) {
    // The TUN is non-blocking, so a full kernel queue returns EAGAIN instead
    // of parking the only thread that reads ACKs and runs the timers. Drop
    // the packet and account for it; a frozen transport is worse than loss.
    let written = unsafe { libc::write(fd, packet.as_ptr() as *const libc::c_void, packet.len()) };
    if written == packet.len() as isize {
        stats
            .rx_bytes
            .fetch_add(packet.len() as u64, Ordering::Relaxed);
    } else {
        stats.dropped_rx.fetch_add(1, Ordering::Relaxed);
    }
}

fn inject_client_id(packet: &mut [u8], reserved: [u8; 3]) {
    if packet.len() >= 4 && (1..=4).contains(&packet[0]) {
        packet[1..4].copy_from_slice(&reserved);
    }
}

fn strip_client_id(packet: &mut [u8]) {
    if packet.len() >= 4 && (1..=4).contains(&packet[0]) {
        packet[1..4].fill(0);
    }
}

#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" {
    fn __android_log_write(
        prio: i32,
        tag: *const std::os::raw::c_char,
        text: *const std::os::raw::c_char,
    ) -> i32;
}

fn logcat(message: &str) {
    #[cfg(target_os = "android")]
    {
        if let Ok(text) = std::ffi::CString::new(message) {
            unsafe {
                __android_log_write(
                    3,
                    b"LintasCore\0".as_ptr() as *const std::os::raw::c_char,
                    text.as_ptr(),
                );
            }
        }
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = message;
    }
}

fn read_string(env: &mut jni::Env, value: JString) -> Option<String> {
    value.try_to_string(env).ok()
}

fn read_bytes(env: &jni::Env, array: JByteArray) -> Vec<u8> {
    let length = array.len(env).unwrap_or(0);
    if length == 0 {
        return Vec::new();
    }
    let mut buffer = vec![0i8; length];
    if array.get_region(env, 0, &mut buffer).is_err() {
        return Vec::new();
    }
    buffer.into_iter().map(|value| value as u8).collect()
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_startWireGuard<'local>(
    mut unowned: EnvUnowned<'local>,
    _class: JClass<'local>,
    tun_fd: jint,
    udp_fd: jint,
    private_key: JByteArray<'local>,
    peer_public_key: JByteArray<'local>,
    reserved: JByteArray<'local>,
    peer_address: JString<'local>,
    peer_port: jint,
    dns_resolvers: JString<'local>,
    dns_local: JString<'local>,
    dns_cache_enabled: bool,
) -> jlong {
    unowned
        .with_env(|env| -> Result<jlong, jni::errors::Error> {
            Ok(start_wireguard(
                env,
                tun_fd,
                udp_fd,
                private_key,
                peer_public_key,
                reserved,
                peer_address,
                peer_port,
                dns_resolvers,
                dns_local,
                dns_cache_enabled,
            ))
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[allow(clippy::too_many_arguments)]
fn start_wireguard(
    env: &mut jni::Env,
    tun_fd: jint,
    udp_fd: jint,
    private_key: JByteArray,
    peer_public_key: JByteArray,
    reserved: JByteArray,
    peer_address: JString,
    peer_port: jint,
    dns_resolvers: JString,
    dns_local: JString,
    dns_cache_enabled: bool,
) -> jlong {
    if tun_fd < 0 || udp_fd < 0 {
        return 0;
    }

    let private_bytes = read_bytes(env, private_key);
    let peer_bytes = read_bytes(env, peer_public_key);
    let reserved_bytes = read_bytes(env, reserved);

    if private_bytes.len() != 32 || peer_bytes.len() != 32 {
        return 0;
    }

    let Some(peer_host) = read_string(env, peer_address) else {
        return 0;
    };
    let peer_ip: IpAddr = match peer_host.parse() {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let peer = SocketAddr::new(peer_ip, peer_port as u16);

    let mut private_key_array = [0u8; 32];
    private_key_array.copy_from_slice(&private_bytes);
    let mut peer_key_array = [0u8; 32];
    peer_key_array.copy_from_slice(&peer_bytes);
    let mut reserved_array = [0u8; 3];
    if reserved_bytes.len() == 3 {
        reserved_array.copy_from_slice(&reserved_bytes);
    }

    let tunn = Tunn::new(
        StaticSecret::from(private_key_array),
        PublicKey::from(peer_key_array),
        None,
        Some(25),
        0,
        None,
    );

    let stop = Arc::new(AtomicBool::new(false));
    let stats = Arc::new(Stats::new());
    let dns = Arc::new(Mutex::new(dns::DnsCache::new(
        dns_cache_enabled,
        &read_string(env, dns_resolvers).unwrap_or_default(),
        &read_string(env, dns_local).unwrap_or_default(),
    )));

    let alive = Arc::new(AtomicBool::new(true));
    let last_error = Arc::new(Mutex::new(None));
    let thread_stop = stop.clone();
    let thread_stats = stats.clone();
    let thread_dns = dns.clone();
    let thread_alive = alive.clone();
    let thread_error = last_error.clone();
    let spawned = thread::Builder::new()
        .name("lintas-wireguard".to_string())
        .spawn(move || {
            if let Err(error) = wireguard_loop(
                tun_fd,
                udp_fd,
                tunn,
                reserved_array,
                peer,
                thread_stop,
                thread_stats,
                thread_dns,
            ) {
                let message = format!("{error:?}");
                logcat(&format!("wireguard: {message}"));
                if let Ok(mut slot) = thread_error.lock() {
                    *slot = Some(message);
                }
            }
            thread_alive.store(false, Ordering::Relaxed);
        });

    match spawned {
        Ok(thread) => Box::into_raw(Box::new(Handle {
            stop,
            stats,
            alive,
            last_error,
            thread: Some(thread),
        })) as jlong,
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_startMasque<'local>(
    mut unowned: EnvUnowned<'local>,
    _class: JClass<'local>,
    tun_fd: jint,
    udp_fd: jint,
    cert_pem: JString<'local>,
    key_pem: JString<'local>,
    peer_address: JString<'local>,
    peer_port: jint,
    local_address: JString<'local>,
    local_port: jint,
    sni: JString<'local>,
    dns_resolvers: JString<'local>,
    dns_local: JString<'local>,
    dns_cache_enabled: bool,
) -> jlong {
    unowned
        .with_env(|env| -> Result<jlong, jni::errors::Error> {
            Ok(start_masque(
                env,
                tun_fd,
                udp_fd,
                cert_pem,
                key_pem,
                peer_address,
                peer_port,
                local_address,
                local_port,
                sni,
                dns_resolvers,
                dns_local,
                dns_cache_enabled,
            ))
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[allow(clippy::too_many_arguments)]
fn start_masque(
    env: &mut jni::Env,
    tun_fd: jint,
    udp_fd: jint,
    cert_pem: JString,
    key_pem: JString,
    peer_address: JString,
    peer_port: jint,
    local_address: JString,
    local_port: jint,
    sni: JString,
    dns_resolvers: JString,
    dns_local: JString,
    dns_cache_enabled: bool,
) -> jlong {
    if tun_fd < 0 || udp_fd < 0 {
        return 0;
    }

    let Some(cert_pem) = read_string(env, cert_pem) else {
        return 0;
    };
    let Some(key_pem) = read_string(env, key_pem) else {
        return 0;
    };
    let Some(peer_host) = read_string(env, peer_address) else {
        return 0;
    };
    let Some(local_host) = read_string(env, local_address) else {
        return 0;
    };
    let Some(sni) = read_string(env, sni) else {
        return 0;
    };

    let peer_ip: IpAddr = match peer_host.parse() {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let local_ip: IpAddr = match local_host.parse() {
        Ok(value) => value,
        Err(_) => return 0,
    };
    let peer = SocketAddr::new(peer_ip, peer_port as u16);
    let local = SocketAddr::new(local_ip, local_port as u16);

    let config = masque::MasqueConfig {
        tun_fd,
        udp_fd,
        cert_pem,
        key_pem,
        peer,
        local,
        sni,
        dns_resolvers: read_string(env, dns_resolvers).unwrap_or_default(),
        dns_local: read_string(env, dns_local).unwrap_or_default(),
        dns_cache_enabled,
    };

    let stop = Arc::new(AtomicBool::new(false));
    let stats = Arc::new(Stats::new());

    let alive = Arc::new(AtomicBool::new(true));
    let last_error = Arc::new(Mutex::new(None));
    let thread_stop = stop.clone();
    let thread_stats = stats.clone();
    let thread_alive = alive.clone();
    let thread_error = last_error.clone();
    let spawned = thread::Builder::new()
        .name("lintas-masque".to_string())
        .spawn(move || {
            if let Err(error) = masque::run(config, thread_stop, thread_stats) {
                let message = format!("{error:?}");
                logcat(&format!("masque: {message}"));
                if let Ok(mut slot) = thread_error.lock() {
                    *slot = Some(message);
                }
            }
            thread_alive.store(false, Ordering::Relaxed);
        });

    match spawned {
        Ok(thread) => Box::into_raw(Box::new(Handle {
            stop,
            stats,
            alive,
            last_error,
            thread: Some(thread),
        })) as jlong,
        Err(_) => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_stop<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }

    let boxed = unsafe { Box::from_raw(handle as *mut Handle) };
    boxed.shutdown();
    // Dropping the Box frees the handle; it must not be used again after stop.
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_isRunning<'local>(
    _env: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    if handle == 0 {
        return false;
    }
    let state = unsafe { &*(handle as *const Handle) };
    state.alive.load(Ordering::Relaxed)
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_lastError<'local>(
    mut unowned: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jstring {
    let message = if handle == 0 {
        String::new()
    } else {
        let state = unsafe { &*(handle as *const Handle) };
        state
            .last_error
            .lock()
            .ok()
            .and_then(|error| error.clone())
            .unwrap_or_default()
    };
    unowned
        .with_env(|env| -> Result<jstring, jni::errors::Error> {
            Ok(env.new_string(message)?.into_raw())
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[no_mangle]
pub extern "system" fn Java_app_lintas_core_NativeCore_stats<'local>(
    mut unowned: EnvUnowned<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jlongArray {
    let (
        packets,
        tx_bytes,
        rx_bytes,
        net_rx,
        net_tx,
        established,
        dropped,
        burst,
        tx_deferred,
        rtt_ms,
        cwnd_bytes,
        lost,
        retrans,
        dns_hits,
        dns_entries,
        dns_refreshes,
        udp_send_errors,
        tx_invalid,
        rx_invalid,
    ) = if handle == 0 {
        (0, 0, 0, 0, 0, false, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    } else {
        let state = unsafe { &*(handle as *const Handle) };
        (
            state.stats.packets.load(Ordering::Relaxed),
            state.stats.bytes.load(Ordering::Relaxed),
            state.stats.rx_bytes.load(Ordering::Relaxed),
            state.stats.net_rx_packets.load(Ordering::Relaxed),
            state.stats.net_tx_packets.load(Ordering::Relaxed),
            state.stats.established.load(Ordering::Relaxed),
            state.stats.dropped_rx.load(Ordering::Relaxed),
            state.stats.net_rx_burst.load(Ordering::Relaxed),
            state.stats.tx_deferred.load(Ordering::Relaxed),
            state.stats.rtt_ms.load(Ordering::Relaxed),
            state.stats.cwnd_bytes.load(Ordering::Relaxed),
            state.stats.lost_packets.load(Ordering::Relaxed),
            state.stats.retrans_packets.load(Ordering::Relaxed),
            state.stats.dns_hits.load(Ordering::Relaxed),
            state.stats.dns_entries.load(Ordering::Relaxed),
            state.stats.dns_refreshes.load(Ordering::Relaxed),
            state.stats.udp_send_errors.load(Ordering::Relaxed),
            state.stats.tx_invalid.load(Ordering::Relaxed),
            state.stats.rx_invalid.load(Ordering::Relaxed),
        )
    };

    unowned
        .with_env(|env| -> Result<jlongArray, jni::errors::Error> {
            let array = JLongArray::new(env, 19)?;
            let values = [
                packets as jlong,
                tx_bytes as jlong,
                net_rx as jlong,
                net_tx as jlong,
                rx_bytes as jlong,
                established as jlong,
                dropped as jlong,
                burst as jlong,
                tx_deferred as jlong,
                rtt_ms as jlong,
                cwnd_bytes as jlong,
                lost as jlong,
                retrans as jlong,
                dns_hits as jlong,
                dns_entries as jlong,
                dns_refreshes as jlong,
                udp_send_errors as jlong,
                tx_invalid as jlong,
                rx_invalid as jlong,
            ];
            array.set_region(env, 0, &values)?;
            Ok(array.into_raw() as jlongArray)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shutdown_releases_handle_resources() {
        let stop = Arc::new(AtomicBool::new(false));
        let alive = Arc::new(AtomicBool::new(true));
        let weak_stop = Arc::downgrade(&stop);
        let handle = Handle {
            stop: stop.clone(),
            stats: Arc::new(Stats::new()),
            alive: alive.clone(),
            last_error: Arc::new(Mutex::new(None)),
            thread: None,
        };

        handle.shutdown();
        assert!(stop.load(Ordering::Relaxed));
        assert!(!alive.load(Ordering::Relaxed));
        drop(stop);
        assert!(
            weak_stop.upgrade().is_none(),
            "stopping a handle must drop it instead of leaking its Arc state"
        );
    }

    #[test]
    fn recovery_window_arms_once_and_expires() {
        let start = Instant::now();
        let mut recovery = RecoveryDeadline::new();

        assert!(!recovery.expired(start));
        assert!(recovery.arm(start), "first expiry starts the window");
        assert!(
            !recovery.arm(start + Duration::from_secs(1)),
            "repeated expiries must not restart the handshake"
        );
        assert!(!recovery.expired(start + WIREGUARD_RECOVERY_TIMEOUT / 2));
        assert!(recovery.expired(start + WIREGUARD_RECOVERY_TIMEOUT));
    }

    #[test]
    fn a_reply_closes_the_recovery_window() {
        let start = Instant::now();
        let mut recovery = RecoveryDeadline::new();

        recovery.arm(start);
        recovery.clear();

        assert!(!recovery.expired(start + WIREGUARD_RECOVERY_TIMEOUT * 2));
        assert!(recovery.arm(start + WIREGUARD_RECOVERY_TIMEOUT * 2));
    }

    #[test]
    fn handshake_watch_keeps_the_first_deadline() {
        let start = Instant::now();
        let mut watch = HandshakeWatch::new();

        assert!(!watch.expired(start));
        watch.observe_tx(&[WIREGUARD_HANDSHAKE_INIT], start);
        watch.observe_tx(&[WIREGUARD_HANDSHAKE_INIT], start + Duration::from_secs(5));

        assert!(
            !watch.expired(start + WIREGUARD_HANDSHAKE_TIMEOUT - Duration::from_secs(1)),
            "a retransmission must not push the deadline forward"
        );
        assert!(watch.expired(start + WIREGUARD_HANDSHAKE_TIMEOUT));
    }

    #[test]
    fn a_handshake_response_closes_the_watch() {
        let start = Instant::now();
        let mut watch = HandshakeWatch::new();

        watch.observe_tx(&[WIREGUARD_HANDSHAKE_INIT], start);
        watch.observe_rx(&[WIREGUARD_HANDSHAKE_RESPONSE]);

        assert!(!watch.expired(start + WIREGUARD_HANDSHAKE_TIMEOUT * 2));
    }

    #[test]
    fn data_traffic_does_not_close_a_pending_handshake() {
        let start = Instant::now();
        let mut watch = HandshakeWatch::new();

        watch.observe_tx(&[WIREGUARD_HANDSHAKE_INIT], start);
        watch.observe_rx(&[WIREGUARD_DATA]);

        // An old session can still deliver data while the new handshake is
        // unanswered; only a handshake response proves the path recovered.
        assert!(watch.expired(start + WIREGUARD_HANDSHAKE_TIMEOUT));
    }

    #[test]
    fn padding_rounds_up_to_sixteen_and_stops_at_mtu() {
        assert_eq!(padded_transport_len(20, TUN_MTU), 32);
        assert_eq!(padded_transport_len(32, TUN_MTU), 32);
        assert_eq!(padded_transport_len(1270, TUN_MTU), 1280);
        assert_eq!(padded_transport_len(1279, TUN_MTU), 1280);
        assert_eq!(padded_transport_len(1280, TUN_MTU), 1280);
        assert_eq!(
            padded_transport_len(1281, TUN_MTU),
            1281,
            "a packet already past the MTU is not made larger"
        );
    }

    #[test]
    fn an_authenticated_packet_can_move_the_endpoint() {
        let mut peer: SocketAddr = "162.159.192.1:2408".parse().unwrap();
        adopt_endpoint(&mut peer, Some("162.159.193.7:2408".parse().unwrap()));
        assert_eq!(peer, "162.159.193.7:2408".parse().unwrap());

        adopt_endpoint(&mut peer, Some("[2606:4700::1]:2408".parse().unwrap()));
        assert_eq!(
            peer.to_string(),
            "162.159.193.7:2408",
            "a different socket family is ignored"
        );
    }

    #[test]
    fn wireguard_handshake_and_packet_roundtrip() {
        let a_secret = StaticSecret::from([1u8; 32]);
        let b_secret = StaticSecret::from([2u8; 32]);
        let a_public = PublicKey::from(&a_secret);
        let b_public = PublicKey::from(&b_secret);

        let mut a = Tunn::new(a_secret, b_public, None, None, 0, None);
        let mut b = Tunn::new(b_secret, a_public, None, None, 1, None);

        let packet = [
            0x45, 0x00, 0x00, 0x14, 0x00, 0x00, 0x00, 0x00, 0x40, 0x01, 0x00, 0x00, 0x0a, 0x00,
            0x00, 0x01, 0x0a, 0x00, 0x00, 0x02,
        ];
        let mut a_out = vec![0u8; 2048];
        let mut b_out = vec![0u8; 2048];

        let init = match a.encapsulate(&packet, &mut a_out) {
            TunnResult::WriteToNetwork(p) => p.to_vec(),
            _ => panic!("expected handshake initiation"),
        };

        let response = match b.decapsulate(None, &init, &mut b_out) {
            TunnResult::WriteToNetwork(p) => p.to_vec(),
            _ => panic!("expected handshake response"),
        };
        assert_eq!(response[0], 2);

        let _ = a.decapsulate(None, &response, &mut a_out);
        let data = match a.decapsulate(None, &[], &mut a_out) {
            TunnResult::WriteToNetwork(p) => p.to_vec(),
            TunnResult::Done => panic!("queued packet was not flushed"),
            TunnResult::Err(e) => panic!("unexpected error: {e:?}"),
            _ => panic!("unexpected result while flushing"),
        };
        assert_eq!(data[0], 4);

        match b.decapsulate(None, &data, &mut b_out) {
            TunnResult::WriteToTunnelV4(p, _) | TunnResult::WriteToTunnelV6(p, _) => {
                assert_eq!(p, packet);
            }
            _ => panic!("expected packet to be written to tunnel"),
        }
    }
}
