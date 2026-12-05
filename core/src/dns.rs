use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::time::{Duration, Instant};

/// Entries kept before the soonest-expiring one is dropped. A browsing session
/// touches a few dozen names, so this is generous without being unbounded.
const MAX_ENTRIES: usize = 256;

/// Refresh a name once its remaining TTL falls below this many seconds, capped
/// so a long-lived record is not refreshed a minute early.
const REFRESH_MAX_AHEAD_SECS: u32 = 30;

/// Below this TTL a record is not worth refreshing: the query traffic would be
/// larger than the benefit the cache provides.
const REFRESH_MIN_TTL: u32 = 15;

/// Names not seen for this long are left to expire instead of being kept warm.
const REFRESH_IDLE_LIMIT: Duration = Duration::from_secs(15 * 60);

/// A lost refresh reply retries after this long.
const REFRESH_RETRY: Duration = Duration::from_secs(10);

/// Refresh queries sent per timer tick, so a cache full of expiring names does
/// not turn into a burst.
const REFRESH_BATCH: usize = 4;

/// Outstanding refresh queries. Each one holds a synthetic source port.
const PENDING_LIMIT: usize = 16;

/// How long a refresh query may stay outstanding. Past this its slot is freed,
/// so a resolver that never answers cannot stop refreshing permanently.
const PENDING_TIMEOUT: Duration = Duration::from_secs(10);

/// Source ports for refresh queries. Kept below the kernel's ephemeral range
/// (32768-60999 on Android) so the system never hands this port to an app by
/// accident: a collision would let a refresh reply be mistaken for an app's
/// answer, or the other way round.
const REFRESH_PORT_BASE: u16 = 20000;
const REFRESH_PORT_SPAN: u16 = 10000;

const DNS_PORT: u16 = 53;
const HEADER_LEN: usize = 12;
const MAX_NAME_LEN: usize = 253;

#[derive(Clone, PartialEq, Eq, Hash)]
struct Key {
    /// Dotted, case-folded, never a pointer.
    name: String,
    qtype: u16,
    qclass: u16,
    /// DNSSEC-OK bit of the query. A resolver may include RRSIG records only
    /// when it is set, so the two answers are not interchangeable.
    dnssec_ok: bool,
}

impl Key {
    fn wire_name(&self) -> Vec<u8> {
        let mut wire = Vec::with_capacity(self.name.len() + 2);
        for label in self.name.split('.') {
            if label.is_empty() || label.len() > 63 {
                continue;
            }
            wire.push(label.len() as u8);
            wire.extend_from_slice(label.as_bytes());
        }
        wire.push(0);
        wire
    }
}

struct Entry {
    /// The resolver's answer, kept verbatim so records this code does not
    /// understand (SVCB, RRSIG, CAA) survive.
    response: Vec<u8>,
    /// End of the question section inside `response`.
    question_end: usize,
    /// Every answer TTL field: byte offset and the value the resolver sent.
    ttls: Vec<(usize, u32)>,
    /// Smallest answer TTL; the entry is dead once this many seconds pass.
    min_ttl: u32,
    stored_at: Instant,
    last_used: Instant,
    last_refresh: Option<Instant>,
}

impl Entry {
    fn elapsed_secs(&self, now: Instant) -> u32 {
        now.saturating_duration_since(self.stored_at).as_secs() as u32
    }

    fn remaining(&self, now: Instant) -> u32 {
        self.min_ttl.saturating_sub(self.elapsed_secs(now))
    }

    /// The remaining TTL at which a background refresh should start.
    fn refresh_threshold(&self) -> u32 {
        (self.min_ttl / 4).clamp(5, REFRESH_MAX_AHEAD_SECS)
    }
}

/// DNS cache for the tunnel.
///
/// Android already caches answers in netd, so a passive cache would almost
/// never answer anything: both caches expire on the same TTL. This one is
/// warm: it watches the queries that pass through, answers them locally while
/// the answer is fresh, and re-resolves a name shortly before its TTL runs out
/// so the next lookup is already in the cache. A cache that cannot parse a
/// packet simply leaves it alone; every path fails open.
pub struct DnsCache {
    enabled: bool,
    resolvers: Vec<IpAddr>,
    local: Vec<IpAddr>,
    entries: HashMap<Key, Entry>,
    /// Refresh queries in flight: the query ID and the name asked, plus when it
    /// was sent so a lost reply cannot occupy a slot forever and stop
    /// refreshing for good.
    pending: HashMap<u16, (u16, Key, Instant)>,
    next_port: u16,
    /// Rotates which resolver a refresh goes to, so a blocked or saturated
    /// primary does not stop every refresh while real queries fall through to
    /// the secondary.
    next_resolver: usize,
    hits: u64,
    refreshed: u64,
}

impl DnsCache {
    pub fn new(enabled: bool, resolvers: &str, local: &str) -> Self {
        Self {
            enabled,
            resolvers: parse_addresses(resolvers),
            local: parse_addresses(local),
            entries: HashMap::new(),
            pending: HashMap::new(),
            next_port: 0,
            next_resolver: 0,
            hits: 0,
            refreshed: 0,
        }
    }

    #[cfg(test)]
    fn test_cache(resolvers: &str, local: &str) -> Self {
        Self::new(true, resolvers, local)
    }

    pub fn hits(&self) -> u64 {
        self.hits
    }

    pub fn entries(&self) -> u64 {
        self.entries.len() as u64
    }

    pub fn refresh_count(&self) -> u64 {
        self.refreshed
    }

    /// Answers a DNS query locally when a fresh answer is cached.
    ///
    /// Returns the complete IP packet to write back to the TUN, or `None` to
    /// let the packet continue through the tunnel.
    pub fn intercept_outbound(&mut self, packet: &[u8], now: Instant) -> Option<Vec<u8>> {
        if !self.enabled {
            return None;
        }
        let udp = parse_udp(packet)?;
        if udp.dport != DNS_PORT || !self.is_resolver(udp.dst) {
            return None;
        }
        let question = parse_question(udp.payload)?;
        let key = Key {
            name: question.name.clone(),
            qtype: question.qtype,
            qclass: question.qclass,
            dnssec_ok: question.dnssec_ok,
        };
        let entry = self.entries.get_mut(&key)?;
        let elapsed = entry.elapsed_secs(now);
        if elapsed >= entry.min_ttl {
            return None;
        }
        let payload = build_cached_payload(&entry.response, entry.question_end, entry.ttls.as_slice(), udp.payload, elapsed)?;
        // A query whose question section differs in length cannot be spliced
        // into the stored answer: compression pointers inside it would move.
        let reply = build_udp_packet(udp.dst, udp.dport, udp.src, udp.sport, &payload)?;
        entry.last_used = now;
        self.hits += 1;
        Some(reply)
    }

    /// Inspects a packet arriving from the tunnel. Returns true when the packet
    /// is a reply to a background refresh and must not reach the TUN.
    pub fn observe_inbound(&mut self, packet: &[u8], now: Instant) -> bool {
        if !self.enabled {
            return false;
        }
        let Some(udp) = parse_udp(packet) else {
            return false;
        };
        if udp.sport != DNS_PORT || !self.is_resolver(udp.src) {
            return false;
        }

        // A reply to one of our own refresh queries is consumed here: its only
        // purpose is to update the cache.
        let refresh = if self.local.contains(&udp.dst) {
            self.pending.get(&udp.dport).cloned()
        } else {
            None
        };
        if let Some((id, key, _)) = refresh {
            // Both the port and the query ID must match. An app that happened
            // to own the same port would still have a different ID, and its
            // answer is then delivered normally instead of being swallowed.
            let expected_id = udp
                .payload
                .get(0..2)
                .map(|bytes| u16::from_be_bytes([bytes[0], bytes[1]]));
            if expected_id != Some(id) {
                return false;
            }
            if let Some((question, answer)) = cacheable_response(udp.payload) {
                let matches = question.name == key.name
                    && question.qtype == key.qtype
                    && question.qclass == key.qclass
                    && question.dnssec_ok == key.dnssec_ok;
                if matches {
                    self.store(key, answer, now, true);
                    self.pending.remove(&udp.dport);
                    return true;
                }
            }
            return false;
        }

        // Any other answer teaches the cache. It is still forwarded to the app.
        if let Some((question, answer)) = cacheable_response(udp.payload) {
            let key = Key {
                name: question.name,
                qtype: question.qtype,
                qclass: question.qclass,
                dnssec_ok: question.dnssec_ok,
            };
            self.store(key, answer, now, false);
        }
        false
    }

    /// Produces refresh queries for entries close to expiry. The caller sends
    /// them through the tunnel as ordinary IP packets.
    pub fn maybe_refresh(&mut self, now: Instant) -> Vec<Vec<u8>> {
        if !self.enabled || self.local.is_empty() {
            return Vec::new();
        }
        self.pending
            .retain(|_, (_, _, sent)| now.saturating_duration_since(*sent) < PENDING_TIMEOUT);
        if self.pending.len() >= PENDING_LIMIT {
            return Vec::new();
        }
        let mut due: Vec<Key> = self
            .entries
            .iter()
            .filter(|(_, entry)| {
                entry.min_ttl >= REFRESH_MIN_TTL
                    && entry.remaining(now) > 0
                    && entry.remaining(now) <= entry.refresh_threshold()
                    && now.saturating_duration_since(entry.last_used) < REFRESH_IDLE_LIMIT
                    && entry
                        .last_refresh
                        .map(|last| now.saturating_duration_since(last) >= REFRESH_RETRY)
                        .unwrap_or(true)
            })
            .map(|(key, _)| key.clone())
            .take(REFRESH_BATCH)
            .collect();
        due.sort_by_key(|key| key.name.clone());

        let mut queries = Vec::new();
        for key in due {
            let resolvers: Vec<IpAddr> = self
                .resolvers
                .iter()
                .copied()
                .filter(|address| self.local.iter().any(|local| same_family(local, address)))
                .collect();
            if resolvers.is_empty() {
                break;
            }
            let resolver = resolvers[self.next_resolver % resolvers.len()];
            self.next_resolver = self.next_resolver.wrapping_add(1);
            let Some(local) = self
                .local
                .iter()
                .copied()
                .find(|local| same_family(local, &resolver))
            else {
                continue;
            };
            let Some(port) = self.allocate_port() else {
                break;
            };
            let id = refresh_id();
            let Some(packet) = build_refresh_query(&key, local, port, resolver, id) else {
                continue;
            };
            self.pending.insert(port, (id, key.clone(), now));
            if let Some(entry) = self.entries.get_mut(&key) {
                entry.last_refresh = Some(now);
            }
            self.refreshed += 1;
            queries.push(packet);
        }
        queries
    }

    /// Drops expired entries so the map cannot grow without bound.
    pub fn expire(&mut self, now: Instant) {
        self.entries.retain(|_, entry| entry.min_ttl > entry.elapsed_secs(now));
    }

    fn store(&mut self, key: Key, answer: CachedAnswer, now: Instant, refreshed: bool) {
        if self.entries.len() >= MAX_ENTRIES && !self.entries.contains_key(&key) {
            if let Some(oldest) = self
                .entries
                .iter()
                .min_by_key(|(_, entry)| entry.remaining(now))
                .map(|(key, _)| key.clone())
            {
                self.entries.remove(&oldest);
            }
        }
        let last_refresh = if refreshed {
            Some(now)
        } else {
            self.entries.get(&key).and_then(|entry| entry.last_refresh)
        };
        self.entries.insert(
            key,
            Entry {
                response: answer.response,
                question_end: answer.question_end,
                ttls: answer.ttls,
                min_ttl: answer.min_ttl,
                stored_at: now,
                last_used: now,
                last_refresh,
            },
        );
    }

    fn is_resolver(&self, address: IpAddr) -> bool {
        self.resolvers.iter().any(|resolver| *resolver == address)
    }

    fn allocate_port(&mut self) -> Option<u16> {
        for _ in 0..1024 {
            self.next_port = self.next_port.wrapping_add(1) % REFRESH_PORT_SPAN;
            let port = REFRESH_PORT_BASE + self.next_port;
            if !self.pending.contains_key(&port) {
                return Some(port);
            }
        }
        None
    }
}

/// Cheap packet-level check used to keep the cache out of the way for bulk
/// traffic: only UDP/53 toward the resolver can be answered from the cache.
/// The resolver match itself needs the cache's state and happens under its
/// lock; this runs on every packet and costs a handful of comparisons.
pub fn is_dns_query(packet: &[u8]) -> bool {
    matches!(parse_udp(packet), Some(udp) if udp.dport == DNS_PORT)
}

/// The inbound counterpart: only UDP/53 from a resolver can teach the cache.
pub fn is_dns_response(packet: &[u8]) -> bool {
    matches!(parse_udp(packet), Some(udp) if udp.sport == DNS_PORT)
}

fn parse_addresses(value: &str) -> Vec<IpAddr> {
    value
        .split([',', ' ', '\t', '\n'])
        .filter(|part| !part.is_empty())
        .filter_map(|part| part.trim().parse::<IpAddr>().ok())
        .collect()
}

fn same_family(a: &IpAddr, b: &IpAddr) -> bool {
    matches!((a, b), (IpAddr::V4(_), IpAddr::V4(_)) | (IpAddr::V6(_), IpAddr::V6(_)))
}

struct Question {
    name: String,
    qtype: u16,
    qclass: u16,
    /// Offset just past QTYPE/QCLASS, in the same packet.
    end: usize,
    dnssec_ok: bool,
}

/// Parses a standard query: one question, opcode 0, QR clear.
fn parse_question(data: &[u8]) -> Option<Question> {
    if data.len() < HEADER_LEN {
        return None;
    }
    let flags = u16::from_be_bytes([data[2], data[3]]);
    if flags & 0x8000 != 0 || (flags >> 11) & 0x0f != 0 {
        return None;
    }
    if u16::from_be_bytes([data[4], data[5]]) != 1 {
        return None;
    }
    let (name, end) = parse_question_name(data)?;
    let qtype = u16::from_be_bytes([*data.get(end)?, *data.get(end + 1)?]);
    let qclass = u16::from_be_bytes([*data.get(end + 2)?, *data.get(end + 3)?]);
    Some(Question {
        name,
        qtype,
        qclass,
        end: end + 4,
        dnssec_ok: query_dnssec_ok(data, end + 4),
    })
}

/// Reads a name that must not be compressed, returning the case-folded dotted
/// form and the offset after the terminating zero.
fn parse_question_name(data: &[u8]) -> Option<(String, usize)> {
    let mut offset = HEADER_LEN;
    let mut name = String::new();
    loop {
        let length = *data.get(offset)? as usize;
        if length == 0 {
            offset += 1;
            break;
        }
        if length & 0xc0 != 0 {
            // Compression is not used in a question this cache would answer.
            return None;
        }
        let label = data.get(offset + 1..offset + 1 + length)?;
        let lower = label.to_ascii_lowercase();
        if !name.is_empty() {
            name.push('.');
        }
        name.push_str(std::str::from_utf8(&lower).ok()?);
        if name.len() > MAX_NAME_LEN {
            return None;
        }
        offset += 1 + length;
    }
    if name.is_empty() {
        return None;
    }
    Some((name, offset))
}

/// A response the cache may keep, with the byte offsets of every answer TTL.
struct CachedAnswer {
    response: Vec<u8>,
    question_end: usize,
    ttls: Vec<(usize, u32)>,
    min_ttl: u32,
}

/// Accepts only complete, positive, untruncated answers. Negative and empty
/// answers are left out on purpose: a stale NXDOMAIN is worse than a lookup.
fn cacheable_response(data: &[u8]) -> Option<(Question, CachedAnswer)> {
    if data.len() < HEADER_LEN {
        return None;
    }
    let flags = u16::from_be_bytes([data[2], data[3]]);
    if flags & 0x8000 == 0 || (flags >> 11) & 0x0f != 0 {
        return None;
    }
    if flags & 0x0200 != 0 {
        return None; // truncated
    }
    if flags & 0x000f != 0 {
        return None; // NXDOMAIN, SERVFAIL, REFUSED
    }
    if u16::from_be_bytes([data[4], data[5]]) != 1 {
        return None;
    }
    let answers = u16::from_be_bytes([data[6], data[7]]);
    if answers == 0 {
        return None;
    }

    let (name, after_name) = parse_question_name(data)?;
    let qtype = u16::from_be_bytes([*data.get(after_name)?, *data.get(after_name + 1)?]);
    let qclass = u16::from_be_bytes([*data.get(after_name + 2)?, *data.get(after_name + 3)?]);
    let question_end = after_name + 4;
    let question = Question {
        name,
        qtype,
        qclass,
        end: question_end,
        // Filled in below, once the additional section has been reached.
        dnssec_ok: false,
    };

    let mut ttls = Vec::with_capacity(answers as usize);
    let mut min_ttl = u32::MAX;
    let mut offset = question_end;
    for _ in 0..answers {
        offset = skip_name(data, offset)?;
        let rtype = u16::from_be_bytes([*data.get(offset)?, *data.get(offset + 1)?]);
        // rclass occupies the next two bytes.
        let ttl_offset = offset + 4;
        let ttl = u32::from_be_bytes([
            *data.get(ttl_offset)?,
            *data.get(ttl_offset + 1)?,
            *data.get(ttl_offset + 2)?,
            *data.get(ttl_offset + 3)?,
        ]);
        let rdlength =
            u16::from_be_bytes([*data.get(offset + 8)?, *data.get(offset + 9)?]) as usize;
        if rtype != 41 {
            ttls.push((ttl_offset, ttl));
            min_ttl = min_ttl.min(ttl);
        }
        offset = offset + 10 + rdlength;
        if offset > data.len() {
            return None;
        }
    }
    if ttls.is_empty() || min_ttl == 0 {
        return None;
    }

    // The OPT record lives in the additional section, after the authority
    // records. Its DO bit says whether this answer carries DNSSEC records, so
    // it belongs in the cache key.
    let authorities = u16::from_be_bytes([data[8], data[9]]);
    let additional = u16::from_be_bytes([data[10], data[11]]);
    for _ in 0..authorities {
        offset = skip_name(data, offset)?;
        let rdlength =
            u16::from_be_bytes([*data.get(offset + 8)?, *data.get(offset + 9)?]) as usize;
        offset = offset + 10 + rdlength;
        if offset > data.len() {
            return None;
        }
    }
    let dnssec_ok = opt_dnssec_ok(data, offset, additional);
    let question = Question { dnssec_ok, ..question };

    Some((
        question,
        CachedAnswer {
            response: data.to_vec(),
            question_end,
            ttls,
            min_ttl,
        },
    ))
}

/// Reads the DNSSEC-OK bit from an OPT record among `count` records starting
/// at `offset`. Records of other types are skipped; no OPT means false.
fn opt_dnssec_ok(data: &[u8], mut offset: usize, count: u16) -> bool {
    for _ in 0..count {
        let Some(after_name) = skip_name(data, offset) else {
            return false;
        };
        let rtype = data
            .get(after_name..after_name + 2)
            .map(|bytes| u16::from_be_bytes([bytes[0], bytes[1]]))
            .unwrap_or(0);
        let ttl = data
            .get(after_name + 4..after_name + 8)
            .map(|bytes| u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
            .unwrap_or(0);
        let rdlength = data
            .get(after_name + 8..after_name + 10)
            .map(|bytes| u16::from_be_bytes([bytes[0], bytes[1]]) as usize)
            .unwrap_or(0);
        if rtype == 41 {
            return ttl & 0x8000 != 0;
        }
        offset = after_name + 10 + rdlength;
        if offset > data.len() {
            return false;
        }
    }
    false
}

/// The DNSSEC-OK bit of a query, read from its additional section.
fn query_dnssec_ok(data: &[u8], additional_offset: usize) -> bool {
    let arcount = data
        .get(10..12)
        .map(|bytes| u16::from_be_bytes([bytes[0], bytes[1]]))
        .unwrap_or(0);
    opt_dnssec_ok(data, additional_offset, arcount)
}

/// Skips a possibly compressed name, returning the offset after it.
fn skip_name(data: &[u8], mut offset: usize) -> Option<usize> {
    let mut steps = 0;
    loop {
        let length = *data.get(offset)? as usize;
        if length & 0xc0 == 0xc0 {
            return Some(offset + 2);
        }
        if length & 0xc0 != 0 {
            return None;
        }
        offset += 1;
        if length == 0 {
            return Some(offset);
        }
        offset += length;
        if offset > data.len() {
            return None;
        }
        steps += 1;
        if steps > 128 {
            return None;
        }
    }
}

/// Builds the answer payload: the cached response with this query's ID, its
/// exact question bytes, and TTLs reduced by the time spent in the cache.
fn build_cached_payload(
    response: &[u8],
    question_end: usize,
    ttls: &[(usize, u32)],
    query: &[u8],
    elapsed: u32,
) -> Option<Vec<u8>> {
    let question = parse_question(query)?;
    if question.end - HEADER_LEN != question_end - HEADER_LEN {
        return None;
    }
    let mut payload = response.to_vec();
    payload[0] = query[0];
    payload[1] = query[1];
    payload[HEADER_LEN..question_end].copy_from_slice(&query[HEADER_LEN..question.end]);
    for &(offset, ttl) in ttls {
        let remaining = ttl.checked_sub(elapsed)?;
        if remaining == 0 {
            return None;
        }
        payload[offset..offset + 4].copy_from_slice(&remaining.to_be_bytes());
    }
    Some(payload)
}

fn build_refresh_query(
    key: &Key,
    local: IpAddr,
    local_port: u16,
    resolver: IpAddr,
    id: u16,
) -> Option<Vec<u8>> {
    let mut payload = Vec::with_capacity(HEADER_LEN + key.name.len() + 6);
    payload.extend_from_slice(&id.to_be_bytes());
    payload.extend_from_slice(&[0x01, 0x00]); // standard query, recursion desired
    payload.extend_from_slice(&[0x00, 0x01]); // QDCOUNT
    payload.extend_from_slice(&[0x00, 0x00]); // ANCOUNT
    payload.extend_from_slice(&[0x00, 0x00]); // NSCOUNT
    payload.extend_from_slice(&[0x00, 0x00]); // ARCOUNT
    payload.extend_from_slice(&key.wire_name());
    payload.extend_from_slice(&key.qtype.to_be_bytes());
    payload.extend_from_slice(&key.qclass.to_be_bytes());
    build_udp_packet(local, local_port, resolver, DNS_PORT, &payload)
}

fn refresh_id() -> u16 {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|value| value.subsec_nanos())
        .unwrap_or(0);
    (nanos & 0xffff) as u16
}

/// The addresses and ports of a UDP packet, plus its payload.
struct UdpView<'a> {
    src: IpAddr,
    dst: IpAddr,
    sport: u16,
    dport: u16,
    payload: &'a [u8],
}

fn parse_udp(packet: &[u8]) -> Option<UdpView<'_>> {
    match packet.first()? >> 4 {
        4 => {
            if packet.len() < 20 {
                return None;
            }
            let ihl = ((packet[0] & 0x0f) as usize) * 4;
            if ihl < 20 || packet.len() < ihl + 8 {
                return None;
            }
            if packet[9] != 17 {
                return None;
            }
            // Fragments are forwarded untouched: reassembling here would mean
            // holding state for traffic this cache does not need to see.
            let fragment = u16::from_be_bytes([packet[6], packet[7]]);
            if fragment & 0x3fff != 0 {
                return None;
            }
            let src = IpAddr::V4(Ipv4Addr::new(
                packet[12], packet[13], packet[14], packet[15],
            ));
            let dst = IpAddr::V4(Ipv4Addr::new(
                packet[16], packet[17], packet[18], packet[19],
            ));
            parse_udp_header(packet, ihl, src, dst)
        }
        6 => {
            if packet.len() < 40 || packet[6] != 17 {
                return None;
            }
            let mut src = [0u8; 16];
            src.copy_from_slice(&packet[8..24]);
            let mut dst = [0u8; 16];
            dst.copy_from_slice(&packet[24..40]);
            parse_udp_header(
                packet,
                40,
                IpAddr::V6(Ipv6Addr::from(src)),
                IpAddr::V6(Ipv6Addr::from(dst)),
            )
        }
        _ => None,
    }
}

fn parse_udp_header<'a>(
    packet: &'a [u8],
    offset: usize,
    src: IpAddr,
    dst: IpAddr,
) -> Option<UdpView<'a>> {
    let sport = u16::from_be_bytes([*packet.get(offset)?, *packet.get(offset + 1)?]);
    let dport = u16::from_be_bytes([*packet.get(offset + 2)?, *packet.get(offset + 3)?]);
    let length = u16::from_be_bytes([*packet.get(offset + 4)?, *packet.get(offset + 5)?]) as usize;
    if length < 8 {
        return None;
    }
    let end = (offset + length).min(packet.len());
    if end <= offset + 8 {
        return None;
    }
    Some(UdpView {
        src,
        dst,
        sport,
        dport,
        payload: &packet[offset + 8..end],
    })
}

fn build_udp_packet(
    src: IpAddr,
    sport: u16,
    dst: IpAddr,
    dport: u16,
    payload: &[u8],
) -> Option<Vec<u8>> {
    let udp_len = 8 + payload.len();
    if udp_len > u16::MAX as usize {
        return None;
    }
    match (src, dst) {
        (IpAddr::V4(src), IpAddr::V4(dst)) => {
            let total = 20 + udp_len;
            if total > u16::MAX as usize {
                return None;
            }
            let mut packet = vec![0u8; total];
            packet[0] = 0x45;
            packet[2..4].copy_from_slice(&(total as u16).to_be_bytes());
            packet[6..8].copy_from_slice(&0x4000u16.to_be_bytes()); // DF
            packet[8] = 64;
            packet[9] = 17;
            packet[12..16].copy_from_slice(&src.octets());
            packet[16..20].copy_from_slice(&dst.octets());
            let header_checksum = checksum(&[&packet[..20]]);
            packet[10..12].copy_from_slice(&header_checksum.to_be_bytes());
            write_udp(&mut packet[20..], sport, dport, payload);
            let pseudo = ipv4_pseudo(src, dst, udp_len as u16);
            let udp_checksum = checksum(&[&pseudo, &packet[20..]]);
            packet[26..28].copy_from_slice(&udp_checksum_or_ones(udp_checksum).to_be_bytes());
            Some(packet)
        }
        (IpAddr::V6(src), IpAddr::V6(dst)) => {
            let mut packet = vec![0u8; 40 + udp_len];
            packet[0] = 0x60;
            packet[4..6].copy_from_slice(&(udp_len as u16).to_be_bytes());
            packet[6] = 17;
            packet[7] = 64;
            packet[8..24].copy_from_slice(&src.octets());
            packet[24..40].copy_from_slice(&dst.octets());
            write_udp(&mut packet[40..], sport, dport, payload);
            let pseudo = ipv6_pseudo(src, dst, udp_len as u16);
            let udp_checksum = checksum(&[&pseudo, &packet[40..]]);
            packet[46..48].copy_from_slice(&udp_checksum_or_ones(udp_checksum).to_be_bytes());
            Some(packet)
        }
        _ => None,
    }
}

fn write_udp(header: &mut [u8], sport: u16, dport: u16, payload: &[u8]) {
    header[0..2].copy_from_slice(&sport.to_be_bytes());
    header[2..4].copy_from_slice(&dport.to_be_bytes());
    header[4..6].copy_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    header[8..].copy_from_slice(payload);
}

fn ipv4_pseudo(src: Ipv4Addr, dst: Ipv4Addr, udp_len: u16) -> Vec<u8> {
    let mut pseudo = Vec::with_capacity(12);
    pseudo.extend_from_slice(&src.octets());
    pseudo.extend_from_slice(&dst.octets());
    pseudo.push(0);
    pseudo.push(17);
    pseudo.extend_from_slice(&udp_len.to_be_bytes());
    pseudo
}

fn ipv6_pseudo(src: Ipv6Addr, dst: Ipv6Addr, udp_len: u16) -> Vec<u8> {
    let mut pseudo = Vec::with_capacity(40);
    pseudo.extend_from_slice(&src.octets());
    pseudo.extend_from_slice(&dst.octets());
    pseudo.extend_from_slice(&(udp_len as u32).to_be_bytes());
    pseudo.extend_from_slice(&[0, 0, 0, 17]);
    pseudo
}

fn udp_checksum_or_ones(value: u16) -> u16 {
    if value == 0 {
        0xffff
    } else {
        value
    }
}

fn checksum(parts: &[&[u8]]) -> u16 {
    let mut sum = 0u32;
    let mut pending: Option<u8> = None;
    for part in parts {
        let mut index = 0;
        if let Some(high) = pending.take() {
            if let Some(&low) = part.first() {
                sum += u32::from(u16::from_be_bytes([high, low]));
                index = 1;
            } else {
                pending = Some(high);
                continue;
            }
        }
        while index + 1 < part.len() {
            sum += u32::from(u16::from_be_bytes([part[index], part[index + 1]]));
            index += 2;
        }
        if index < part.len() {
            pending = Some(part[index]);
        }
    }
    if let Some(high) = pending {
        sum += u32::from(u16::from_be_bytes([high, 0]));
    }
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    !(sum as u16)
}

#[cfg(test)]
mod tests {
    use super::*;

    const CLIENT: &str = "172.16.0.2";
    const RESOLVER: &str = "94.140.14.14";

    fn client() -> IpAddr {
        CLIENT.parse().unwrap()
    }

    fn resolver() -> IpAddr {
        RESOLVER.parse().unwrap()
    }

    /// A query as Android sends it: source port 40000, one A question.
    fn query(id: u16, name: &str) -> Vec<u8> {
        let mut payload = Vec::new();
        payload.extend_from_slice(&id.to_be_bytes());
        payload.extend_from_slice(&[0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]);
        for label in name.split('.') {
            payload.push(label.len() as u8);
            payload.extend_from_slice(label.as_bytes());
        }
        payload.push(0);
        payload.extend_from_slice(&[0x00, 0x01, 0x00, 0x01]);
        build_udp_packet(client(), 40000, resolver(), DNS_PORT, &payload).unwrap()
    }

    /// A response carrying one A record and one CNAME, like a CDN name.
    fn response(id: u16, name: &str, address: [u8; 4], ttl: u32) -> Vec<u8> {
        let mut payload = Vec::new();
        payload.extend_from_slice(&id.to_be_bytes());
        payload.extend_from_slice(&[0x81, 0x80, 0x00, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00]);
        let question_start = payload.len();
        for label in name.split('.') {
            payload.push(label.len() as u8);
            payload.extend_from_slice(label.as_bytes());
        }
        payload.push(0);
        payload.extend_from_slice(&[0x00, 0x01, 0x00, 0x01]);

        // CNAME answer with a compression pointer to the question name.
        payload.extend_from_slice(&[0xc0, question_start as u8]);
        payload.extend_from_slice(&[0x00, 0x05, 0x00, 0x01]);
        payload.extend_from_slice(&ttl.to_be_bytes());
        let cname = b"\x03cdn\x07example\x00";
        payload.extend_from_slice(&(cname.len() as u16).to_be_bytes());
        payload.extend_from_slice(cname);

        // A answer for the CNAME target.
        payload.extend_from_slice(&[0xc0, question_start as u8]);
        payload.extend_from_slice(&[0x00, 0x01, 0x00, 0x01]);
        payload.extend_from_slice(&ttl.to_be_bytes());
        payload.extend_from_slice(&4u16.to_be_bytes());
        payload.extend_from_slice(&address);
        build_udp_packet(resolver(), DNS_PORT, client(), 40000, &payload).unwrap()
    }

    fn payload_of(packet: &[u8]) -> &[u8] {
        parse_udp(packet).unwrap().payload
    }

    #[test]
    fn a_cached_answer_is_served_with_the_query_id_and_a_shrunk_ttl() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        let learned = response(0x1111, "www.example.com", [93, 184, 216, 34], 120);
        assert!(!cache.observe_inbound(&learned, now), "the first answer still reaches the app");

        let reply = cache
            .intercept_outbound(&query(0x2222, "www.example.com"), now + Duration::from_secs(20))
            .expect("the second query must be answered from the cache");

        let udp = parse_udp(&reply).unwrap();
        assert_eq!(udp.src, resolver(), "reply comes from the resolver");
        assert_eq!(udp.dst, client(), "reply goes to the client");
        assert_eq!(udp.sport, DNS_PORT);
        assert_eq!(udp.dport, 40000);
        assert_eq!(udp.payload[0..2], 0x2222u16.to_be_bytes());
        // Both answers carried TTL 120, twenty seconds elapsed.
        let ttls = answer_ttls(udp.payload);
        assert_eq!(ttls, vec![100, 100]);
        assert_eq!(cache.hits(), 1);
    }

    #[test]
    fn an_expired_answer_is_not_served() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 30), now);
        assert!(cache
            .intercept_outbound(&query(2, "example.com"), now + Duration::from_secs(30))
            .is_none());
    }

    #[test]
    fn queries_for_other_resolvers_and_ports_are_left_alone() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 60), Instant::now());
        let other = build_udp_packet(
            client(),
            40000,
            "9.9.9.9".parse().unwrap(),
            DNS_PORT,
            payload_of(&query(2, "example.com")),
        )
        .unwrap();
        assert!(cache.intercept_outbound(&other, Instant::now()).is_none());
    }

    #[test]
    fn a_negative_answer_is_not_cached() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        let mut reply = response(1, "missing.example", [0, 0, 0, 0], 60);
        let payload = parse_udp(&reply).unwrap().payload.to_vec();
        let mut with_rcode = payload.clone();
        with_rcode[3] = 0x83; // NXDOMAIN
        reply = build_udp_packet(resolver(), DNS_PORT, client(), 40000, &with_rcode).unwrap();
        assert!(!cache.observe_inbound(&reply, now));
        assert!(cache
            .intercept_outbound(&query(2, "missing.example"), now)
            .is_none());
        let _ = payload;
    }

    #[test]
    fn a_refresh_query_is_built_sent_and_learned() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 40), now);

        let queries = cache.maybe_refresh(now + Duration::from_secs(35));
        assert_eq!(queries.len(), 1, "35 of 40 seconds used is inside the refresh window");
        let refresh = parse_udp(&queries[0]).unwrap();
        assert_eq!(refresh.src, client());
        assert_eq!(refresh.dst, resolver());
        assert_eq!(refresh.dport, DNS_PORT);
        assert!(cache.maybe_refresh(now + Duration::from_secs(36)).is_empty(),
            "a pending refresh is not duplicated");

        // A real reply carries the same ID as the refresh it answers.
        let refresh_id = u16::from_be_bytes([refresh.payload[0], refresh.payload[1]]);
        let refresh_response = response(refresh_id, "example.com", [5, 6, 7, 8], 60);
        let refresh_reply = build_udp_packet(
            resolver(),
            DNS_PORT,
            client(),
            refresh.sport,
            payload_of(&refresh_response),
        )
        .unwrap();
        assert!(cache.observe_inbound(&refresh_reply, now + Duration::from_secs(36)),
            "the refresh reply is consumed, not delivered to the app");

        // An answer on the same port with a different ID belongs to an app, not
        // to the refresh, and must be delivered normally.
        let stranger = build_udp_packet(
            resolver(),
            DNS_PORT,
            client(),
            refresh.sport,
            payload_of(&response(refresh_id.wrapping_add(1), "example.com", [9, 9, 9, 9], 60)),
        )
        .unwrap();
        assert!(!cache.observe_inbound(&stranger, now + Duration::from_secs(36)),
            "a different ID on the same port is an app answer, not a refresh reply");
        assert_eq!(cache.entries(), 1);

        let served = cache
            .intercept_outbound(&query(3, "example.com"), now + Duration::from_secs(36))
            .unwrap();
        let ttls = answer_ttls(parse_udp(&served).unwrap().payload);
        assert_eq!(ttls, vec![60, 60], "the cache now holds the refreshed answer");
    }

    #[test]
    fn ipv6_resolvers_and_clients_are_handled() {
        let mut cache = DnsCache::test_cache("2a10:50c0::ad1:ff", "2606:4700:110::2");
        let now = Instant::now();
        let learned_response = response(1, "example.com", [1, 2, 3, 4], 60);
        let payload = payload_of(&learned_response);
        let from = "2a10:50c0::ad1:ff".parse().unwrap();
        let to = "2606:4700:110::2".parse().unwrap();
        let learned = build_udp_packet(from, DNS_PORT, to, 40000, payload).unwrap();
        assert!(!cache.observe_inbound(&learned, now));

        let query_response = query(9, "example.com");
        let query_payload = payload_of(&query_response);
        let ask = build_udp_packet(to, 40000, from, DNS_PORT, query_payload).unwrap();
        let reply = cache.intercept_outbound(&ask, now).expect("IPv6 cache hit");
        let udp = parse_udp(&reply).unwrap();
        assert_eq!(udp.dst, to);
        assert_eq!(udp.sport, DNS_PORT);
        assert_eq!(udp.dport, 40000);
    }

    #[test]
    fn a_malformed_packet_is_never_answered() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 60), Instant::now());
        let mut broken = query(2, "example.com");
        broken.truncate(20);
        assert!(cache.intercept_outbound(&broken, Instant::now()).is_none());
    }

    #[test]
    fn a_disabled_cache_does_nothing_at_all() {
        let mut cache = DnsCache::new(false, RESOLVER, CLIENT);
        let now = Instant::now();
        assert!(!cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 60), now));
        assert!(cache
            .intercept_outbound(&query(2, "example.com"), now)
            .is_none());
        assert!(cache.maybe_refresh(now + Duration::from_secs(3600)).is_empty());
        assert_eq!(cache.entries(), 0);
        assert_eq!(cache.hits(), 0);
    }

    #[test]
    fn only_dns_traffic_is_classified_as_dns() {
        assert!(is_dns_query(&query(1, "example.com")));
        assert!(!is_dns_query(&response(1, "example.com", [1, 2, 3, 4], 60)));
        assert!(is_dns_response(&response(1, "example.com", [1, 2, 3, 4], 60)));
        assert!(!is_dns_response(&query(1, "example.com")));
    }

    #[test]
    fn an_answer_learned_from_a_different_port_answers_the_app() {
        // Android asks from a fresh source port each time; the cached answer is
        // keyed by name and type, not by port, so it must still match.
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 60), now);
        let query_packet = query(7, "example.com");
        let payload = payload_of(&query_packet);
        let ask = build_udp_packet(client(), 55555, resolver(), DNS_PORT, payload).unwrap();
        let reply = cache
            .intercept_outbound(&ask, now)
            .expect("same name from another port must hit");
        let udp = parse_udp(&reply).unwrap();
        assert_eq!(udp.dport, 55555);
    }

    #[test]
    fn a_dnssec_query_does_not_reuse_a_plain_answer() {
        // The two answers can differ: a resolver adds RRSIG records only when
        // the DO bit is set, so serving the plain answer would break a
        // validating client.
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        cache.observe_inbound(&response(1, "example.com", [1, 2, 3, 4], 60), now);
        let plain = query(2, "example.com");
        assert!(cache.intercept_outbound(&plain, now).is_some());

        let mut with_do = plain.clone();
        // ARCOUNT=1 and an OPT record with the DO bit.
        let udp = parse_udp(&plain).unwrap();
        let mut payload = udp.payload.to_vec();
        payload[11] = 1;
        payload.extend_from_slice(&[0x00, 0x00, 0x29, 0x10, 0x00, 0x00, 0x00, 0x80, 0x00, 0x00, 0x00]);
        with_do = build_udp_packet(client(), 40000, resolver(), DNS_PORT, &payload).unwrap();
        assert!(cache.intercept_outbound(&with_do, now).is_none());
    }

    #[test]
    fn names_are_matched_case_insensitively() {
        let mut cache = DnsCache::test_cache(RESOLVER, CLIENT);
        let now = Instant::now();
        cache.observe_inbound(&response(1, "www.example.com", [1, 2, 3, 4], 60), now);
        assert!(cache
            .intercept_outbound(&query(2, "WWW.Example.COM"), now)
            .is_some());
    }

    #[test]
    fn ipv4_checksums_are_valid() {
        let packet = build_udp_packet(client(), 40000, resolver(), DNS_PORT, b"hello").unwrap();
        assert_eq!(checksum(&[&packet[..20]]), 0, "IPv4 header sum");
        let pseudo = ipv4_pseudo(
            Ipv4Addr::new(172, 16, 0, 2),
            Ipv4Addr::new(94, 140, 14, 14),
            13,
        );
        assert_eq!(checksum(&[&pseudo, &packet[20..]]), 0, "UDP sum");
    }

    fn answer_ttls(payload: &[u8]) -> Vec<u32> {
        let (_, answer) = cacheable_response(payload).expect("well-formed response");
        answer
            .ttls
            .iter()
            .map(|&(offset, _)| {
                u32::from_be_bytes([
                    answer.response[offset],
                    answer.response[offset + 1],
                    answer.response[offset + 2],
                    answer.response[offset + 3],
                ])
            })
            .collect()
    }
}
