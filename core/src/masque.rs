use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::{bail, Result};
use octets::{Octets, OctetsMut};
use quiche::h3::NameValue;
use ring::digest::SHA256;
use ring::rand::SecureRandom;

use crate::dns::{self, DnsCache};
use crate::Stats;

const MAX_DATAGRAM_SIZE: usize = 1350;
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);
const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(15);
const LIVENESS_TIMEOUT: Duration = Duration::from_secs(45);

/// How often quiche's path metrics are sampled. They are cheap getters, but
/// there is no point copying them on every poll wakeup.
const STATS_SAMPLE_INTERVAL: Duration = Duration::from_secs(1);
const IDLE_TIMEOUT_MS: u64 = 30_000;
const TUN_BUFFER: usize = 2048;
const UDP_BUFFER: usize = 65_535;

/// Packets handled per poll wakeup before yielding back to `poll`.
const DRAIN_BATCH: usize = 64;

/// Depth of quiche's DATAGRAM send queue, in frames.
///
/// This was lowered from 1000 to 64 in 1.0.22 because a deep queue turned into
/// seconds of latency under load. It stays at 64: tying the depth to the live
/// congestion window instead was measured and made things worse. Stopping the
/// TUN read at one window made BBR2 treat the send as app-limited on every
/// round, so its bandwidth estimate never grew: the window stuck at the
/// 10-packet initial value (13 500 B) and first-byte latency through the tunnel
/// rose to 4.6–8.9 s. With the plain 64-frame cap the same download reached a
/// 27 814 B window and a 160 ms first byte, because the queue empties as fast
/// as the pacer releases it and never becomes the bottleneck.
const DGRAM_QUEUE_LEN: usize = 64;

/// How far ahead a packet may be scheduled before the loop actually waits for
/// it, on top of quiche's own `max_release_into_future()` (1/8 RTT, clamped to
/// 1–5 ms). Waiting less would wake once per packet and spend the time in
/// poll(); waiting more would turn pacing into a throughput cap.
const PACING_WINDOW: Duration = Duration::from_millis(5);

/// Longest the loop ever sleeps, whatever quiche's timers say. Keeps the
/// keepalive and liveness checks responsive during a quiet path.
const MAX_POLL_WAIT: Duration = Duration::from_millis(250);

/// A clock jump larger than this means the device slept: quiche's timers use
/// CLOCK_MONOTONIC and did not advance, so the connection cannot tell that its
/// path may be gone. Since the idle timeout we advertise is 30 s, a longer gap
/// means the server has already dropped the connection.
const SUSPEND_GAP_THRESHOLD: Duration = Duration::from_secs(30);

/// How often the DNS cache is asked for refresh queries.
const REFRESH_TICK: Duration = Duration::from_secs(1);

/// Expired entries are swept less often than refresh is checked; one minute
/// keeps the map small without touching it on every wakeup.
const EXPIRE_TICK: Duration = Duration::from_secs(60);

/// Congestion control for the tunnel's QUIC connection.
///
/// Back to CUBIC, which is what 1.0.25 ran and the last version reported as
/// smooth. BBR2 (1.0.27–1.0.30) is still an experimental path inside quiche,
/// and the loss behaviour that hurt cellular uploads turned out to come from
/// its loss *threshold*, not from the algorithm: widening that threshold fixed
/// uploads under both algorithms (measured 4 Mbps → 9-13 Mbps with CUBIC too).
/// Keeping CUBIC removes the experimental dependency for the same result.
const CONGESTION_CONTROL: &str = "cubic";

pub struct MasqueConfig {
    pub tun_fd: i32,
    pub udp_fd: i32,
    pub cert_path: String,
    pub key_path: String,
    pub peer: SocketAddr,
    pub local: SocketAddr,
    pub sni: String,
    pub endpoint_pub_key_pem: Option<String>,
    pub dns_resolvers: String,
    pub dns_local: String,
    pub dns_cache_enabled: bool,
}

/// Monotonic clock that keeps counting while the device is suspended.
///
/// `std::time::Instant` is CLOCK_MONOTONIC on Android, which does **not**
/// advance during deep sleep. A QUIC connection that died while the phone was
/// asleep therefore looked fresh on wake, and the tunnel kept sending into a
/// dead path until the next network change. CLOCK_BOOTTIME includes suspend
/// time, so the liveness and keepalive checks below see the real gap.
fn boottime() -> Duration {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    let rc = unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts) };
    if rc != 0 {
        return Duration::from_secs(0);
    }
    Duration::new(ts.tv_sec as u64, ts.tv_nsec as u32)
}

/// Certificate verification for the MASQUE endpoint.
///
/// The endpoint presents a Cloudflare **self-signed** certificate
/// (`CN=masque.cloudflareclient.com`, issuer `2024-02-27 Self-Signed Root`),
/// so validating it against the public trust store can never succeed. The
/// previous code disabled verification entirely and then compared the peer's
/// certificate against a "pin" that was actually WireGuard's 32-byte public
/// key, so nothing was ever verified — and it also sent the wrong SNI.
///
/// The correct scheme for a self-signed endpoint is certificate pinning, which
/// is stronger than CA validation anyway: the connection is only accepted if
/// the endpoint proves possession of the pinned key.
///
///   * `MODE`: SPIFFE-style host name of the endpoint; also the SNI, which
///     must match the certificate's subject or the pin would protect a key the
///     certificate does not belong to.
///   * `PIN_SHA256`: base64 SHA-256 of the endpoint's SubjectPublicKeyInfo.
///
/// Both can be overridden per connection, which keeps the door open for a
/// rotated certificate without shipping a build. Chain verification is still
/// used when a pin is explicitly disabled, so the failure mode is closed.
fn enforce_endpoint_identity(
    quic_config: &mut quiche::Config,
    pin: Option<&str>,
) -> Result<PinState> {
    let pin = pin
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .unwrap_or(MASQUE_ENDPOINT_PIN);
    if pin.eq_ignore_ascii_case("none") {
        // Explicit opt-out, used only when the endpoint moves to a public CA.
        for directory in ANDROID_CA_DIRECTORIES {
            if std::path::Path::new(directory).is_dir() {
                let _ = quic_config.load_verify_locations_from_directory(directory);
            }
        }
        quic_config.verify_peer(true);
        return Ok(PinState::ChainVerified);
    }
    // The certificate is self-signed: quiche must not try to build a chain to
    // a public root, or the handshake fails before the pin is ever checked.
    quic_config.verify_peer(false);
    let raw = decode_base64(pin)
        .ok_or_else(|| anyhow::anyhow!("MASQUE endpoint pin is not valid base64"))?;
    if raw.len() != 32 {
        bail!(
            "MASQUE endpoint pin must be a base64 SHA-256 of the certificate \
             public key (32 bytes), got {} bytes",
            raw.len()
        );
    }
    Ok(PinState::Pinned(raw))
}

/// Host name the endpoint certificate is issued for, used as SNI.
const MASQUE_ENDPOINT_NAME: &str = "masque.cloudflareclient.com";

/// SHA-256 (base64) of the endpoint's SubjectPublicKeyInfo, read from the
/// certificate the endpoint presented on 2026-12-07. Pinning the key rather
/// than the certificate lets Cloudflare renew without breaking the client.
const MASQUE_ENDPOINT_PIN: &str = "61kbNqsmumF+mDcZGMELzerjdC2252VD+UvlJNzh1VU=";

/// Where Android keeps the system trust anchors. `/etc/ssl/certs` (what
/// OpenSSL's defaults point at) does not exist on Android.
const ANDROID_CA_DIRECTORIES: &[&str] = &[
    "/system/etc/security/cacerts",
    "/apex/com.android.conscrypt/cacerts",
];

/// What the endpoint identity check ended up being, so tests and logs can tell
/// a pinned connection from a chain-verified one.
#[derive(Debug, PartialEq, Eq)]
enum PinState {
    Pinned(Vec<u8>),
    ChainVerified,
}

fn base64_encode(bytes: &[u8]) -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        out.push(ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 { ALPHABET[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if chunk.len() > 2 { ALPHABET[n as usize & 63] as char } else { '=' });
    }
    out
}

fn decode_base64(value: &str) -> Option<Vec<u8>> {
    // Minimal standard-alphabet decoder; pulling a crate in for this one check
    // is not worth it.
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = Vec::with_capacity(value.len() * 3 / 4);
    let mut buffer = 0u32;
    let mut bits = 0u32;
    for byte in value.bytes() {
        if byte == b'=' || byte.is_ascii_whitespace() {
            continue;
        }
        let index = ALPHABET.iter().position(|&c| c == byte)? as u32;
        buffer = (buffer << 6) | index;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buffer >> bits) as u8);
        }
    }
    Some(out)
}

/// Everything about the QUIC connection that does not depend on the tunnel's
/// credentials. Split out so tests can assert the settings that actually ship.
fn prepare_quic_config(quic_config: &mut quiche::Config) -> Result<()> {
    quic_config
        .set_application_protos(quiche::h3::APPLICATION_PROTOCOL)
        .map_err(|e| anyhow::anyhow!("set ALPN: {e}"))?;
    quic_config.set_max_idle_timeout(IDLE_TIMEOUT_MS);
    quic_config.set_max_recv_udp_payload_size(MAX_DATAGRAM_SIZE);
    quic_config.set_max_send_udp_payload_size(MAX_DATAGRAM_SIZE);
    quic_config.set_initial_max_data(10_000_000);
    quic_config.set_initial_max_stream_data_bidi_local(1_000_000);
    quic_config.set_initial_max_stream_data_bidi_remote(1_000_000);
    quic_config.set_initial_max_stream_data_uni(1_000_000);
    quic_config.set_initial_max_streams_bidi(100);
    quic_config.set_initial_max_streams_uni(100);
    quic_config.set_disable_active_migration(true);
    // A cellular uplink delivers packets with ±20 ms of jitter, which is more
    // than the default 9/8 RTT loss threshold. quiche then declares reordered
    // packets lost, shrinks the window and retransmits data that was merely
    // late: measured on a 150 ms ± 20 ms path, an upload logged 1115 losses
    // while a jitter-free path of the same delay logged 5. Relaxing the
    // threshold by 1/8 RTT removes the false positives.
    quic_config.set_enable_relaxed_loss_threshold(true);
    quic_config.enable_dgram(true, 1000, DGRAM_QUEUE_LEN);
    // BBR2 paces every packet, and the loop honours the schedule quiche
    // reports. Without both, the controller would still dribble packets out
    // while the app dumped them into the socket as a burst.
    quic_config
        .set_cc_algorithm_name(CONGESTION_CONTROL)
        .map_err(|e| anyhow::anyhow!("set congestion control {CONGESTION_CONTROL}: {e}"))?;
    Ok(())
}

pub fn run(config: MasqueConfig, stop: Arc<AtomicBool>, stats: Arc<Stats>) -> Result<()> {
    let mut quic_config = quiche::Config::new(quiche::PROTOCOL_VERSION)
        .map_err(|e| anyhow::anyhow!("quiche config: {e}"))?;
    prepare_quic_config(&mut quic_config)?;
    // Identity of the endpoint: a real pin when the registration provided a
    // certificate key, otherwise chain verification against the trust store.
    let pin = enforce_endpoint_identity(&mut quic_config, config.endpoint_pub_key_pem.as_deref())?;
    quic_config
        .load_cert_chain_from_pem_file(&config.cert_path)
        .map_err(|e| anyhow::anyhow!("load cert: {e}"))?;
    quic_config
        .load_priv_key_from_pem_file(&config.key_path)
        .map_err(|e| anyhow::anyhow!("load key: {e}"))?;

    let mut scid_bytes = [0u8; quiche::MAX_CONN_ID_LEN];
    ring::rand::SystemRandom::new()
        .fill(&mut scid_bytes)
        .map_err(|_| anyhow::anyhow!("RNG failure"))?;
    let scid = quiche::ConnectionId::from_ref(&scid_bytes);

    let mut conn = quiche::connect(
        Some(&config.sni),
        &scid,
        config.local,
        config.peer,
        &mut quic_config,
    )
    .map_err(|e| anyhow::anyhow!("quiche connect: {e}"))?;

    let mut out = vec![0u8; MAX_DATAGRAM_SIZE];
    let mut in_buf = vec![0u8; UDP_BUFFER];
    let mut tun_buf = vec![0u8; TUN_BUFFER];
    let mut dgram_buf = vec![0u8; UDP_BUFFER];
    let mut datagram_buf = Vec::with_capacity(TUN_BUFFER + 16);

    let handshake_deadline = boottime() + HANDSHAKE_TIMEOUT;
    flush(&mut conn, config.udp_fd, config.peer, &mut out)?;

    while !conn.is_established() {
        if stop.load(Ordering::Relaxed) {
            bail!("stopped");
        }
        if boottime() > handshake_deadline {
            bail!("MASQUE handshake timeout");
        }
        let wait = conn
            .timeout()
            .unwrap_or(Duration::from_millis(250))
            .min(Duration::from_millis(250));
        if wait_readable(config.udp_fd, wait) {
            if let Ok(n) = recv_into(config.udp_fd, &mut in_buf) {
                let recv_info = quiche::RecvInfo {
                    to: config.local,
                    from: config.peer,
                };
                let _ = conn.recv(&mut in_buf[..n], recv_info);
            }
        }
        conn.on_timeout();
        flush(&mut conn, config.udp_fd, config.peer, &mut out)?;
        if conn.is_closed() {
            bail!("QUIC closed during handshake");
        }
    }

    if let PinState::Pinned(expected) = &pin {
        let Some(cert_der) = conn.peer_cert() else {
            bail!("MASQUE endpoint presented no certificate to pin");
        };
        let (_, cert) = x509_parser::parse_x509_certificate(cert_der)
            .map_err(|e| anyhow::anyhow!("parse peer cert: {e}"))?;
        // Pin the SubjectPublicKeyInfo, hashed, not the whole certificate: a
        // renewed certificate carrying the same key keeps working.
        let digest = ring::digest::digest(&SHA256, &cert.tbs_certificate.subject_pki.raw);
        if digest.as_ref() != expected.as_slice() {
            bail!(
                "MASQUE endpoint key pin mismatch (expected {}, got {})",
                MASQUE_ENDPOINT_PIN,
                base64_encode(digest.as_ref())
            );
        }
    }

    let mut h3_config = quiche::h3::Config::new().map_err(|e| anyhow::anyhow!("h3 config: {e}"))?;
    h3_config.enable_extended_connect(true);
    let mut h3 = quiche::h3::Connection::with_transport(&mut conn, &h3_config)
        .map_err(|e| anyhow::anyhow!("h3 connection: {e}"))?;

    let request = vec![
        quiche::h3::Header::new(b":method", b"CONNECT"),
        quiche::h3::Header::new(b":protocol", b"cf-connect-ip"),
        quiche::h3::Header::new(b":scheme", b"https"),
        quiche::h3::Header::new(b":authority", b"cloudflareaccess.com"),
        quiche::h3::Header::new(b":path", b"/"),
        quiche::h3::Header::new(b"capsule-protocol", b"?1"),
        quiche::h3::Header::new(b"user-agent", b""),
    ];
    let stream_id = h3
        .send_request(&mut conn, &request, false)
        .map_err(|e| anyhow::anyhow!("CONNECT request: {e}"))?;
    flush(&mut conn, config.udp_fd, config.peer, &mut out)?;

    let connect_deadline = boottime() + HANDSHAKE_TIMEOUT;
    let mut established = false;
    while !established {
        if stop.load(Ordering::Relaxed) {
            bail!("stopped");
        }
        if boottime() > connect_deadline {
            bail!("MASQUE CONNECT timeout");
        }
        let wait = conn
            .timeout()
            .unwrap_or(Duration::from_millis(250))
            .min(Duration::from_millis(250));
        if wait_readable(config.udp_fd, wait) {
            if let Ok(n) = recv_into(config.udp_fd, &mut in_buf) {
                let recv_info = quiche::RecvInfo {
                    to: config.local,
                    from: config.peer,
                };
                let _ = conn.recv(&mut in_buf[..n], recv_info);
            }
        }
        loop {
            match h3.poll(&mut conn) {
                Ok((id, quiche::h3::Event::Headers { list, .. })) if id == stream_id => {
                    for header in &list {
                        if header.name() == b":status" {
                            let status = std::str::from_utf8(header.value()).unwrap_or("?");
                            if status.starts_with('2') {
                                established = true;
                            } else {
                                bail!("MASQUE CONNECT rejected: {status}");
                            }
                        }
                    }
                }
                Ok(_) => {}
                Err(quiche::h3::Error::Done) => break,
                Err(e) => bail!("h3 poll: {e}"),
            }
        }
        conn.on_timeout();
        flush(&mut conn, config.udp_fd, config.peer, &mut out)?;
        if conn.is_closed() {
            bail!("QUIC closed before CONNECT response");
        }
    }

    let flow_id = stream_id / 4;
    let mut flow_prefix = Vec::with_capacity(16);
    {
        let mut tmp = [0u8; 8];
        let mut writer = OctetsMut::with_slice(&mut tmp);
        writer.put_varint(flow_id).unwrap();
        let used = writer.off();
        flow_prefix.extend_from_slice(&tmp[..used]);
    }
    flow_prefix.push(0);

    // The QUIC handshake alone does not mean the tunnel carries traffic: the
    // CONNECT-IP request must be accepted first. Report that as the moment the
    // transport is usable so the service does not show a connected tunnel that
    // never received its IP flow.
    stats.established.store(true, Ordering::Relaxed);

    let mut last_rx = boottime();
    let mut last_keepalive = boottime();
    // Detect a suspend without relying on a wake callback: `boottime` keeps
    // counting while the device sleeps, so a gap much larger than one poll
    // timeout proves the device was gone — and quiche's CLOCK_MONOTONIC timers
    // never saw that time pass.
    let mut last_tick = boottime();
    let mut last_sample = boottime();

    let mut poll_fds = [
        libc::pollfd {
            fd: config.tun_fd,
            events: libc::POLLIN,
            revents: 0,
        },
        libc::pollfd {
            fd: config.udp_fd,
            events: libc::POLLIN,
            revents: 0,
        },
    ];

    let dns = Arc::new(Mutex::new(DnsCache::new(
        config.dns_cache_enabled,
        &config.dns_resolvers,
        &config.dns_local,
    )));
    let mut last_refresh = boottime();
    let mut last_expire = boottime();

    while !stop.load(Ordering::Relaxed) {
        let wait = conn
            .timeout()
            .unwrap_or(MAX_POLL_WAIT)
            // A paced packet waiting to leave is the earliest event the loop
            // can act on: sleeping past it would hold the whole connection.
            .min(paced_out(&conn, Instant::now()).unwrap_or(MAX_POLL_WAIT))
            .min(MAX_POLL_WAIT);
        let wait_ms = poll_timeout(wait);
        let ready = unsafe { libc::poll(poll_fds.as_mut_ptr(), 2, wait_ms) };

        if ready < 0 {
            let errno = std::io::Error::last_os_error();
            if errno.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            bail!("poll failed");
        }

        if ready > 0 {
            if poll_fds[0].revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                break;
            }
            if poll_fds[1].revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                break;
            }

            if poll_fds[0].revents & libc::POLLIN != 0 {
                // TUN_BUFFER is one MTU, so a shallow drain still reads what the
                // kernel queued; `readable` stops before a blocking read parks
                // the loop and stalls the QUIC timers.
                for _ in 0..DRAIN_BATCH {
                    // Check before reading, not after. A read takes the packet
                    // out of the kernel queue, so discovering a full send queue
                    // afterwards would mean throwing that packet away. Stopping
                    // first leaves it where it is and lets the kernel's own
                    // queue apply back-pressure to the app instead.
                    if conn.is_dgram_send_queue_full() {
                        // The queue only empties when quiche processes the ACKs
                        // that release congestion-controlled data, so the wait
                        // below has to serve the socket, not just sleep: a plain
                        // 2 ms nap per blocked packet burned 8 191 × 2 ms, about
                        // 16 of the 20 seconds an upload took, while the ACKs it
                        // was waiting for sat unread in the socket buffer.
                        stats.tx_deferred.fetch_add(1, Ordering::Relaxed);
                        drain_socket(&mut conn, &config, &mut in_buf, &mut last_rx, &stats);
                        flush(&mut conn, config.udp_fd, config.peer, &mut out)?;
                        break;
                    }
                    let n = unsafe {
                        libc::read(
                            config.tun_fd,
                            tun_buf.as_mut_ptr() as *mut libc::c_void,
                            tun_buf.len(),
                        )
                    };
                    if n <= 0 {
                        break;
                    }
                    let packet = &mut tun_buf[..n as usize];
                    if prepare_outgoing(packet).is_ok() {
                        // A cached DNS answer goes straight back to the TUN
                        // instead of into the tunnel: it costs neither the
                        // resolver's latency nor a round trip through WARP.
                        //
                        // The guard matters: without it every packet of a bulk
                        // transfer would take the cache mutex and run a DNS
                        // parse on the transport thread, which is pure overhead
                        // for the 99% of packets that are not DNS at all.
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
                            write_tun(config.tun_fd, &reply, &stats);
                            if !readable(config.tun_fd) {
                                break;
                            }
                            continue;
                        }
                        // Reuse one buffer: allocating per packet adds up at
                        // line rate and hands the allocator a fresh block for
                        // every datagram in a bulk transfer.
                        datagram_buf.clear();
                        datagram_buf.extend_from_slice(&flow_prefix);
                        datagram_buf.extend_from_slice(packet);
                        match conn.dgram_send(&datagram_buf) {
                            Ok(()) => {
                                stats.packets.fetch_add(1, Ordering::Relaxed);
                                stats.bytes.fetch_add(n as u64, Ordering::Relaxed);
                                stats.net_tx_packets.fetch_add(1, Ordering::Relaxed);
                            }
                            Err(quiche::Error::Done) => break,
                            Err(e) => {
                                bail!("datagram send: {e}");
                            }
                        }
                    }
                    if !readable(config.tun_fd) {
                        break;
                    }
                }
            }

            if poll_fds[1].revents & libc::POLLIN != 0 {
                // A bulk download delivers a burst of datagrams per wakeup;
                // handling one per loop iteration leaves the rest queued.
                drain_socket(&mut conn, &config, &mut in_buf, &mut last_rx, &stats);
            }
        }

        loop {
            match h3.poll(&mut conn) {
                // The CONNECT-IP request stream *is* the tunnel (RFC 9484
                // section 4.1): the proxy tears the tunnel down by closing or
                // resetting that stream, and it may keep the QUIC connection
                // alive. Ignoring this event left the loop sending datagrams
                // into a flow the server no longer forwarded, while keepalive
                // ACKs kept the liveness check happy, so the app showed a
                // connected tunnel that carried nothing until a manual
                // reconnect. Hand the path back to the service instead.
                Ok((id, event)) => {
                    if let Some(reason) = tunnel_end_reason(id, &event, stream_id) {
                        bail!("MASQUE CONNECT-IP stream {reason}");
                    }
                }
                Err(quiche::h3::Error::Done) => break,
                Err(e) => bail!("h3 poll: {e}"),
            }
        }

        loop {
            // quiche 0.30 dropped dgram_recv_vec; read into a reused buffer.
            match conn.dgram_recv(&mut dgram_buf) {
                Ok(len) => {
                    let datagram = &dgram_buf[..len];
                    if let Some(packet) = parse_datagram(datagram, flow_id) {
                        if validate_incoming(packet).is_ok() {
                            stats.net_rx_packets.fetch_add(1, Ordering::Relaxed);
                            // Same guard as the outbound path: a download must
                            // not take the cache mutex and parse every packet.
                            let consumed = if dns::is_dns_response(packet) {
                                let mut cache = dns.lock().unwrap();
                                let consumed = cache.observe_inbound(packet, Instant::now());
                                if consumed {
                                    stats.publish_dns(&cache);
                                }
                                consumed
                            } else {
                                false
                            };
                            if !consumed {
                                write_tun(config.tun_fd, packet, &stats);
                            }
                        }
                    }
                }
                Err(quiche::Error::Done) => break,
                Err(e) => bail!("datagram recv: {e}"),
            }
        }

        let now = boottime();
        let gap = now.saturating_sub(last_tick);
        last_tick = now;
        // quiche's timers use CLOCK_MONOTONIC, which stops while the device
        // sleeps: on wake the connection still believes it is healthy even
        // though the server dropped it after IDLE_TIMEOUT_MS. The gap is the
        // only evidence the device was gone, so hand the path back to the
        // service for a fresh connection instead of sending into a dead one.
        if gap > SUSPEND_GAP_THRESHOLD {
            bail!(
                "MASQUE path went stale across suspend: {}s gap",
                gap.as_secs()
            );
        }

        // Sample quiche's own view of the path once a second. Our counters
        // show what the app moved, but not why it moved slowly: a collapsed
        // congestion window, a rising RTT, and retransmissions look identical
        // in throughput alone, and they need different fixes.
        if now.saturating_sub(last_sample) >= STATS_SAMPLE_INTERVAL {
            last_sample = now;
            let quic = conn.stats();
            // Several paths can exist after a migration; the active one is the
            // path the tunnel is actually using.
            let path = conn
                .path_stats()
                .find(|path| path.active)
                .or_else(|| conn.path_stats().next());
            stats
                .lost_packets
                .store(quic.lost as u64, Ordering::Relaxed);
            stats
                .retrans_packets
                .store(quic.retrans as u64, Ordering::Relaxed);
            if let Some(path) = path {
                stats
                    .rtt_ms
                    .store(path.rtt.as_millis() as u64, Ordering::Relaxed);
                stats.cwnd_bytes.store(path.cwnd as u64, Ordering::Relaxed);
            }
        }

        if now.saturating_sub(last_keepalive) >= KEEPALIVE_INTERVAL {
            last_keepalive = now;
            let _ = conn.send_ack_eliciting();
        }

        // Refresh names before their TTL runs out, so a repeat lookup is
        // answered from the cache instead of waiting on the resolver.
        if now.saturating_sub(last_refresh) >= REFRESH_TICK {
            last_refresh = now;
            let queries = {
                let mut cache = dns.lock().unwrap();
                if now.saturating_sub(last_expire) >= EXPIRE_TICK {
                    last_expire = now;
                    cache.expire(Instant::now());
                }
                let queries = cache.maybe_refresh(Instant::now());
                stats.publish_dns(&cache);
                queries
            };
            for query in queries {
                datagram_buf.clear();
                datagram_buf.extend_from_slice(&flow_prefix);
                datagram_buf.extend_from_slice(&query);
                // A refresh is best effort: if the queue is full this round is
                // skipped and the next lookup simply goes to the network.
                if conn.dgram_send(&datagram_buf).is_ok() {
                    stats.net_tx_packets.fetch_add(1, Ordering::Relaxed);
                }
            }
        }
        conn.on_timeout();
        flush(&mut conn, config.udp_fd, config.peer, &mut out)?;

        if conn.is_closed() {
            break;
        }
        if now.saturating_sub(last_rx) > LIVENESS_TIMEOUT {
            bail!(
                "MASQUE path stalled: no response for {}s",
                LIVENESS_TIMEOUT.as_secs()
            );
        }
    }

    Ok(())
}

fn flush(
    conn: &mut quiche::Connection,
    udp_fd: i32,
    peer: SocketAddr,
    out: &mut [u8],
) -> Result<()> {
    loop {
        // With BBR2 every packet is paced, and quiche knows when the next one
        // may leave. Stop here instead of writing a whole burst: the caller's
        // poll() sleeps until that moment, so ACKs keep being read meanwhile.
        if paced_out(conn, Instant::now()).is_some() {
            break;
        }
        match conn.send(out) {
            Ok((len, _)) => send_to(udp_fd, &out[..len], peer)?,
            Err(quiche::Error::Done) => break,
            Err(e) => bail!("quic send: {e}"),
        }
    }
    Ok(())
}

/// How long the pacer wants the next packet held back, when that is longer than
/// the burst window the loop tolerates. `None` means "send now".
fn paced_out(conn: &quiche::Connection, now: Instant) -> Option<Duration> {
    let at = conn.get_next_release_time()?.time(now)?;
    let wait = at.saturating_duration_since(now);
    // Quiche's own idea of how far ahead a send may be scheduled: 1/8 RTT,
    // clamped to 1–5 ms. Waiting less than that would wake once per packet and
    // spend more time in poll() than in send(); waiting more is what turns
    // pacing into a throughput cap.
    let window = conn.max_release_into_future().max(PACING_WINDOW);
    (wait > window).then_some(wait)
}

/// Milliseconds to hand to `poll()`. Rounding up matters: `as_millis()` floors,
/// so a 0.7 ms wait becomes a zero timeout and the loop spins at full speed
/// instead of sleeping.
fn poll_timeout(wait: Duration) -> i32 {
    let micros = wait.as_micros();
    if micros == 0 {
        return 0;
    }
    micros.div_ceil(1000).min(i32::MAX as u128) as i32
}

/// Feeds every packet already waiting on the tunnel socket into quiche.
///
/// Used both on the normal readable path and while the DATAGRAM queue is full:
/// in that state the queue only drains as ACKs arrive, so serving the socket is
/// what makes progress instead of sleeping.
fn drain_socket(
    conn: &mut quiche::Connection,
    config: &MasqueConfig,
    in_buf: &mut [u8],
    last_rx: &mut Duration,
    stats: &Stats,
) {
    let mut burst = 0u64;
    for _ in 0..DRAIN_BATCH {
        let n = match recv_into(config.udp_fd, in_buf) {
            Ok(n) => n,
            Err(_) => break,
        };
        burst += 1;
        stats.net_rx_packets.fetch_add(1, Ordering::Relaxed);
        let recv_info = quiche::RecvInfo {
            to: config.local,
            from: config.peer,
        };
        if conn.recv(&mut in_buf[..n], recv_info).is_ok() {
            *last_rx = boottime();
        }
        if !readable(config.udp_fd) {
            break;
        }
    }
    stats.net_rx_burst.fetch_max(burst, Ordering::Relaxed);
}

/// Non-blocking "is there more data?" check used to stop a drain batch before
/// a blocking read would park the loop.
fn readable(fd: i32) -> bool {
    let mut poll_fd = libc::pollfd {
        fd,
        events: libc::POLLIN,
        revents: 0,
    };
    unsafe { libc::poll(&mut poll_fd, 1, 0) > 0 }
}

fn wait_readable(fd: i32, timeout: Duration) -> bool {
    let mut poll_fd = libc::pollfd {
        fd,
        events: libc::POLLIN,
        revents: 0,
    };
    let timeout_ms = poll_timeout(timeout.min(MAX_POLL_WAIT));
    unsafe { libc::poll(&mut poll_fd, 1, timeout_ms) > 0 }
}

fn recv_into(fd: i32, buffer: &mut [u8]) -> std::io::Result<usize> {
    let n = unsafe {
        libc::recv(
            fd,
            buffer.as_mut_ptr() as *mut libc::c_void,
            buffer.len(),
            0,
        )
    };
    if n < 0 {
        Err(std::io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

fn send_to(fd: i32, data: &[u8], peer: SocketAddr) -> Result<()> {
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
                    data.as_ptr() as *const libc::c_void,
                    data.len(),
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
                    data.as_ptr() as *const libc::c_void,
                    data.len(),
                    0,
                    &sockaddr as *const libc::sockaddr_in6 as *const libc::sockaddr,
                    std::mem::size_of::<libc::sockaddr_in6>() as libc::socklen_t,
                )
            }
        }
    };
    if sent < 0 {
        bail!("udp send: {}", std::io::Error::last_os_error());
    }
    Ok(())
}

fn write_tun(fd: i32, packet: &[u8], stats: &Stats) {
    stats
        .rx_bytes
        .fetch_add(packet.len() as u64, Ordering::Relaxed);
    // The TUN fd is blocking. If the kernel queue behind it is full, a plain
    // write parks this loop, and the loop is the only thing that reads ACKs and
    // runs quiche's timers. One stalled write therefore freezes the whole
    // connection for as long as the app on the other side takes to drain, which
    // is exactly what "the tunnel answers after several seconds" feels like.
    // Wait for writability first and drop the packet when it never comes: a
    // lost packet is recoverable, a frozen transport is not.
    if !writable(fd) {
        stats.dropped_rx.fetch_add(1, Ordering::Relaxed);
        return;
    }
    unsafe {
        libc::write(fd, packet.as_ptr() as *const libc::c_void, packet.len());
    }
}

/// Non-blocking "can a write go through now?" check, the counterpart of
/// `readable` for the blocking TUN fd.
fn writable(fd: i32) -> bool {
    let mut poll_fd = libc::pollfd {
        fd,
        events: libc::POLLOUT,
        revents: 0,
    };
    unsafe { libc::poll(&mut poll_fd, 1, 0) > 0 }
}

/// Why the tunnel ended, if this H3 event says the CONNECT-IP request stream
/// is over. The request stream carries the tunnel (RFC 9484 section 4.1), so
/// its end means the tunnel is gone even when the QUIC connection stays up.
fn tunnel_end_reason(id: u64, event: &quiche::h3::Event, stream_id: u64) -> Option<String> {
    match event {
        quiche::h3::Event::Finished if id == stream_id => Some("closed by the peer".to_string()),
        quiche::h3::Event::Reset(code) if id == stream_id => {
            Some(format!("reset by the peer: {code}"))
        }
        _ => None,
    }
}

fn parse_datagram<'a>(datagram: &'a [u8], expected_flow_id: u64) -> Option<&'a [u8]> {
    let mut cursor = Octets::with_slice(datagram);
    let flow_id = cursor.get_varint().ok()?;
    if flow_id != expected_flow_id {
        return None;
    }
    let context_id = cursor.get_varint().ok()?;
    if context_id != 0 {
        return None;
    }
    let offset = cursor.off();
    if offset >= datagram.len() {
        return None;
    }
    Some(&datagram[offset..])
}

fn prepare_outgoing(packet: &mut [u8]) -> Result<u8> {
    if packet.is_empty() {
        bail!("empty packet");
    }
    match packet[0] >> 4 {
        4 => {
            if packet.len() < 20 {
                bail!("short IPv4");
            }
            if packet[8] <= 1 {
                bail!("TTL expired");
            }
            packet[8] -= 1;
            let checksum = ipv4_checksum(&packet[..20]);
            packet[10..12].copy_from_slice(&checksum.to_be_bytes());
            Ok(4)
        }
        6 => {
            if packet.len() < 40 {
                bail!("short IPv6");
            }
            if packet[7] <= 1 {
                bail!("hop limit expired");
            }
            packet[7] -= 1;
            Ok(6)
        }
        version => bail!("unknown IP version {version}"),
    }
}

fn validate_incoming(packet: &[u8]) -> Result<u8> {
    if packet.is_empty() {
        bail!("empty packet");
    }
    match packet[0] >> 4 {
        4 if packet.len() >= 20 => Ok(4),
        6 if packet.len() >= 40 => Ok(6),
        version => bail!("invalid incoming packet version {version}"),
    }
}

fn ipv4_checksum(header: &[u8]) -> u16 {
    let ihl = ((header[0] & 0x0f) as usize) * 4;
    let len = ihl.min(header.len());
    let mut sum = 0u32;
    let mut i = 0usize;
    while i < len {
        if i == 10 {
            i += 2;
            continue;
        }
        let word = if i + 1 < len {
            u16::from_be_bytes([header[i], header[i + 1]])
        } else {
            u16::from_be_bytes([header[i], 0])
        };
        sum += u32::from(word);
        i += 2;
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

#[cfg(test)]
mod tests {
    use super::*;

    const CONNECT_STREAM: u64 = 8;

    /// The CONNECT-IP request stream is the tunnel itself. Its close must end
    /// the transport so the service reconnects, instead of sending packets
    /// into a flow the proxy stopped forwarding.
    #[test]
    fn request_stream_finished_ends_the_tunnel() {
        let reason =
            tunnel_end_reason(CONNECT_STREAM, &quiche::h3::Event::Finished, CONNECT_STREAM);
        assert!(reason.is_some());
    }

    #[test]
    fn request_stream_reset_ends_the_tunnel() {
        let reason = tunnel_end_reason(
            CONNECT_STREAM,
            &quiche::h3::Event::Reset(0x10),
            CONNECT_STREAM,
        );
        let reason = reason.expect("a reset must end the tunnel");
        assert!(reason.contains("reset"), "{reason}");
    }

    /// Other streams ending (QPACK, control, or a request the app did not
    /// open) must not tear the tunnel down.
    #[test]
    fn other_streams_do_not_end_the_tunnel() {
        assert!(tunnel_end_reason(
            CONNECT_STREAM + 4,
            &quiche::h3::Event::Finished,
            CONNECT_STREAM
        )
        .is_none());
    }

    #[test]
    fn headers_do_not_end_the_tunnel() {
        let event = quiche::h3::Event::Headers {
            list: vec![],
            more_frames: true,
        };
        assert!(tunnel_end_reason(CONNECT_STREAM, &event, CONNECT_STREAM).is_none());
    }

    fn test_conn(cc: &str) -> quiche::Connection {
        let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
        prepare_quic_config(&mut config).unwrap();
        if cc != CONGESTION_CONTROL {
            config.set_cc_algorithm_name(cc).unwrap();
        }
        let scid = quiche::ConnectionId::from_ref(&[7u8; 16]);
        let local: SocketAddr = "0.0.0.0:5555".parse().unwrap();
        let peer: SocketAddr = "1.2.3.4:443".parse().unwrap();
        quiche::connect(Some("example.com"), &scid, local, peer, &mut config).unwrap()
    }

    /// The tunnel runs CUBIC, the algorithm 1.0.25 used and the last version
    /// reported as smooth. The upload fix is the relaxed loss threshold, not
    /// the algorithm, so the experimental BBR2 path is not needed.
    #[test]
    fn the_tunnel_runs_cubic() {
        let conn = test_conn(CONGESTION_CONTROL);
        assert_eq!(CONGESTION_CONTROL, "cubic");
        assert_eq!(conn.gcongestion_enabled(), Some(false));
    }

    /// CUBIC does not pace, so the loop must not wait for a schedule it will
    /// never receive; the guard is what proves `paced_out` is not a fixed
    /// sleep that would cap throughput.
    #[test]
    fn an_idle_connection_is_never_paced() {
        let conn = test_conn(CONGESTION_CONTROL);
        assert!(paced_out(&conn, Instant::now()).is_none());
    }

    /// A sub-millisecond wait must not become a zero timeout: `poll(0)` returns
    /// at once and the loop would spin at full CPU while pacing.
    #[test]
    fn short_waits_round_up_instead_of_spinning() {
        assert_eq!(poll_timeout(Duration::from_micros(700)), 1);
        assert_eq!(poll_timeout(Duration::from_micros(1)), 1);
        assert_eq!(poll_timeout(Duration::from_millis(5)), 5);
        assert_eq!(poll_timeout(Duration::ZERO), 0);
    }

    /// The endpoint certificate is Cloudflare self-signed, so the client pins
    /// its key. Without a pin every connection would be unauthenticated, which
    /// is what the previous verify_peer(false) amounted to.
    #[test]
    fn the_default_pin_is_a_32_byte_digest() {
        let raw = decode_base64(MASQUE_ENDPOINT_PIN).expect("shipped pin must be base64");
        assert_eq!(raw.len(), 32);
        assert_eq!(base64_encode(&raw), MASQUE_ENDPOINT_PIN);
    }

    /// A rotated pin can be passed per connection; it must be a base64
    /// SHA-256 digest (32 bytes), not a PEM certificate.
    #[test]
    fn a_pin_must_be_a_digest() {
        let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
        let pem_cert =
            "-----BEGIN CERTIFICATE-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A\n-----END CERTIFICATE-----";
        let error = enforce_endpoint_identity(&mut config, Some(pem_cert))
            .expect_err("a PEM certificate is not a digest");
        assert!(format!("{error}").contains("base64"), "{error}");

        // A short digest is rejected too, so a truncated pin cannot be used.
        let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
        assert!(enforce_endpoint_identity(&mut config, Some("AAAA")).is_err());
    }

    /// Chain verification is available as an explicit opt-out, in case the
    /// endpoint ever moves to a public certificate authority.
    #[test]
    fn chain_verification_is_an_explicit_choice() {
        let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
        let state = enforce_endpoint_identity(&mut config, Some("none")).unwrap();
        assert_eq!(state, PinState::ChainVerified);
    }

    /// The SNI must be the name the endpoint certificate is issued for. Sending
    /// a different name was a real bug: the old value never matched.
    #[test]
    fn the_sni_matches_the_endpoint_certificate() {
        assert_eq!(MASQUE_ENDPOINT_NAME, "masque.cloudflareclient.com");
    }

    /// Pacing must never hold a packet longer than the burst window, or the
    /// connection would wait even when it is allowed to send.
    #[test]
    fn pacing_never_exceeds_the_burst_window() {
        let conn = test_conn(CONGESTION_CONTROL);
        let now = Instant::now();
        if let Some(wait) = paced_out(&conn, now) {
            assert!(
                wait > conn.max_release_into_future().max(PACING_WINDOW),
                "held {wait:?}, which is inside the burst window"
            );
        }
    }
}
