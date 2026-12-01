// SPDX-License-Identifier: MPL-2.0
//! Discovery through the platform's own service (Bonjour, NSD).
//!
//! The app only moves bytes: Rust picks the random instance name, builds and
//! parses the TXT record (`dropumi_infra::txt`, discovery.md section 4),
//! drops IPv6 and loopback addresses, filters out this device's own
//! advertisement and keeps at most [`MAX_PEERS`] devices, because anyone on
//! the network can advertise. Everything found is a hint; identity is only
//! established by the handshake.

use std::collections::{HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, Weak};

use dropumi_application::ports::Advertisement;
use dropumi_domain::discovery::DiscoveredPeer;
use dropumi_domain::trust::TrustedDevice;
use dropumi_infra::txt;
use dropumi_protocol::limits::SUPPORTED_VERSIONS;

use crate::error::CallbackError;
use crate::mailbox::Mailbox;
use crate::runtime::lock;
use crate::types::{NearbyPeer, NodeEvent};

/// Devices kept in the nearby list.
pub(crate) const MAX_PEERS: usize = 256;
/// Own instance names remembered (one per advertisement in this process).
pub(crate) const OWN_INSTANCES_MAX: usize = 64;
/// The DNS-SD service type.
pub const SERVICE_TYPE: &str = "_dropumi._tcp";

/// One TXT key and its raw value.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TxtEntry {
    /// Key.
    pub key: String,
    /// Raw value bytes.
    pub value: Vec<u8>,
}

/// An advertisement to register.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ServiceAd {
    /// `_dropumi._tcp`.
    pub service_type: String,
    /// Instance name (random; use it unchanged).
    pub instance: String,
    /// TCP port.
    pub port: u16,
    /// TXT record, in order.
    pub txt: Vec<TxtEntry>,
}

/// The platform's discovery service, implemented by the app.
///
/// Every method is called on a thread of its own, never on the main thread
/// of the app and never on the node's runtime thread; it may block briefly.
#[uniffi::export(with_foreign)]
pub trait PlatformDiscovery: Send + Sync {
    /// Registers an advertisement; returns the instance name actually
    /// registered (the platform may rename it on a conflict).
    ///
    /// # Errors
    /// Registration failed; manual addresses keep working.
    fn advertise(&self, ad: ServiceAd) -> Result<String, CallbackError>;

    /// Removes an advertisement (sending goodbye packets where supported).
    ///
    /// # Errors
    /// The platform reported a failure.
    fn withdraw(&self, instance: String) -> Result<(), CallbackError>;

    /// Starts browsing for `_dropumi._tcp` and reports to `sink`.
    ///
    /// # Errors
    /// Browsing could not start.
    fn start_browse(&self, sink: Arc<BrowseSink>) -> Result<(), CallbackError>;

    /// Stops browsing.
    ///
    /// # Errors
    /// The platform reported a failure.
    fn stop_browse(&self) -> Result<(), CallbackError>;
}

/// What the app reports while browsing.
#[derive(Debug, uniffi::Object)]
pub struct BrowseSink {
    table: Weak<PeerTable>,
}

#[uniffi::export]
impl BrowseSink {
    /// A device was resolved: its raw TXT entries, its addresses as text
    /// and its port.
    pub fn resolved(
        &self,
        instance: String,
        txt: Vec<TxtEntry>,
        addresses: Vec<String>,
        port: u16,
    ) {
        if let Some(table) = self.table.upgrade() {
            table.resolved(&instance, &txt, &addresses, port);
        }
    }

    /// A device went away.
    pub fn lost(&self, instance: String) {
        if let Some(table) = self.table.upgrade() {
            table.lost(&instance);
        }
    }

    /// Browsing failed (for example, local network access was denied).
    pub fn failed(&self, reason: String) {
        if let Some(table) = self.table.upgrade() {
            table.mailbox.push(NodeEvent::DiscoveryUnavailable {
                reason: crate::types::display_safe(&reason),
            });
        }
    }
}

/// A discovered record and when it was last resolved (a sequence number).
#[derive(Debug, Clone)]
struct Seen {
    seq: u64,
    peer: DiscoveredPeer,
}

/// Devices currently seen.
///
/// One device can have several records: every advertisement gets a new
/// random instance name, and a device that crashed or was killed sent no
/// goodbye, so its old record stays cached (Android NSD keeps it, possibly
/// with a port that is no longer open). Records with the same `fp` hint and
/// the same name are one device here: only the newest is listed, and a send
/// to it falls back to the others' addresses (`same_device`). Records
/// without a hint are never grouped.
pub(crate) struct PeerTable {
    peers: Mutex<HashMap<String, Seen>>,
    /// Orders resolves, newest highest.
    seq: AtomicU64,
    /// Every instance name this node advertised in this process, oldest
    /// first (at most [`OWN_INSTANCES_MAX`]). A name stays after its
    /// advertisement is withdrawn: the platform can still report the old
    /// record late (before its goodbye), and it must never be listed as a
    /// peer. Names are random per advertisement, so none is another device's.
    own: Mutex<VecDeque<String>>,
    /// This device's own `fp` hint. A record carrying it is this device's
    /// advertisement too, also one an earlier process of the app made under a
    /// name this process never knew (a killed process sends no goodbye, and
    /// Android NSD can still report its record after a restart). A display
    /// filter only: a device that copies the hint hides itself from this list
    /// and gains nothing, since the key is checked on every connection.
    own_hint: Mutex<Option<String>>,
    mailbox: Arc<Mailbox>,
    /// Reads the trust list for "looks like" hints.
    trusted: Box<dyn Fn() -> Vec<TrustedDevice> + Send + Sync>,
    /// Keep loopback addresses (tests on one host only).
    allow_loopback: bool,
}

impl std::fmt::Debug for PeerTable {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PeerTable").finish_non_exhaustive()
    }
}

impl PeerTable {
    pub(crate) fn new(
        mailbox: Arc<Mailbox>,
        trusted: Box<dyn Fn() -> Vec<TrustedDevice> + Send + Sync>,
        allow_loopback: bool,
    ) -> Arc<Self> {
        Arc::new(Self {
            peers: Mutex::default(),
            seq: AtomicU64::new(0),
            own: Mutex::default(),
            own_hint: Mutex::default(),
            mailbox,
            trusted,
            allow_loopback,
        })
    }

    pub(crate) fn sink(self: &Arc<Self>) -> Arc<BrowseSink> {
        Arc::new(BrowseSink {
            table: Arc::downgrade(self),
        })
    }

    /// Remembers one of this device's own instance names.
    pub(crate) fn add_own(&self, instance: &str) {
        {
            let mut own = lock(&self.own);
            if !own.iter().any(|o| o == instance) {
                own.push_back(instance.to_owned());
                while own.len() > OWN_INSTANCES_MAX {
                    own.pop_front();
                }
            }
        }
        self.change(None, |peers| {
            peers.remove(instance);
        });
    }

    /// Sets this device's own `fp` hint (see `own_hint`) and drops the records
    /// that carry it.
    pub(crate) fn set_own_hint(&self, hint: Option<String>) {
        *lock(&self.own_hint) = hint.clone();
        if let Some(hint) = hint {
            self.change(None, |peers| {
                peers.retain(|_, s| s.peer.fp_hint.as_deref() != Some(hint.as_str()));
            });
        }
    }

    /// Forgets an own name whose registration failed (it was never on the
    /// network). A withdrawn advertisement keeps its name: see `own`.
    pub(crate) fn remove_own(&self, instance: &str) {
        lock(&self.own).retain(|o| o != instance);
    }

    fn resolved(&self, instance: &str, entries: &[TxtEntry], addresses: &[String], port: u16) {
        if instance.is_empty() || port == 0 || lock(&self.own).iter().any(|o| o == instance) {
            return;
        }
        let addrs: Vec<IpAddr> = addresses
            .iter()
            .filter_map(|a| a.trim().parse::<Ipv4Addr>().ok())
            .filter(|ip| {
                (self.allow_loopback || !ip.is_loopback())
                    && !ip.is_unspecified()
                    && !ip.is_multicast()
            })
            .map(IpAddr::V4)
            .collect();
        if addrs.is_empty() {
            return;
        }
        // Invalid UTF-8 in a value counts as an empty value (discovery.md
        // section 4.2); keys are text by definition.
        let decoded: Vec<(String, String)> = entries
            .iter()
            .map(|e| {
                (
                    e.key.clone(),
                    String::from_utf8(e.value.clone()).unwrap_or_default(),
                )
            })
            .collect();
        let hints = txt::parse(decoded.iter().map(|(k, v)| (k.as_str(), v.as_str())));
        if hints.fp_hint.is_some() && *lock(&self.own_hint) == hints.fp_hint {
            return;
        }
        let peer = DiscoveredPeer {
            instance: crate::types::display_safe(instance),
            name: hints.name,
            fp_hint: hints.fp_hint,
            addrs,
            port,
            versions: hints.versions,
        };
        let seq = self.seq.fetch_add(1, Ordering::Relaxed);
        let updated = peer.instance.clone();
        self.change(Some(&updated), |peers| {
            if !peers.contains_key(&peer.instance) && peers.len() >= MAX_PEERS {
                return;
            }
            peers.insert(peer.instance.clone(), Seen { seq, peer });
        });
    }

    fn lost(&self, instance: &str) {
        let key = crate::types::display_safe(instance);
        self.change(None, |peers| {
            peers.remove(&key);
        });
    }

    /// Applies a change and reports what it did to the listed devices:
    /// `PeerLost` for rows that went (also a record a newer one of the same
    /// device replaced), then `PeerFound` for rows that came, and for
    /// `updated` when it is listed (a record resolved again).
    fn change(&self, updated: Option<&str>, apply: impl FnOnce(&mut HashMap<String, Seen>)) {
        let (lost, found) = {
            let mut peers = lock(&self.peers);
            let before = visible(&peers);
            apply(&mut peers);
            let after = visible(&peers);
            let lost: Vec<String> = before.difference(&after).cloned().collect();
            let found: Vec<DiscoveredPeer> = peers
                .values()
                .filter(|s| {
                    after.contains(&s.peer.instance)
                        && (!before.contains(&s.peer.instance)
                            || updated == Some(s.peer.instance.as_str()))
                })
                .map(|s| s.peer.clone())
                .collect();
            (lost, found)
        };
        for instance in lost {
            self.mailbox.push(NodeEvent::PeerLost { instance });
        }
        if !found.is_empty() {
            let trusted = (self.trusted)();
            for peer in found {
                self.mailbox.push(NodeEvent::PeerFound {
                    peer: self.nearby(&peer, &trusted),
                });
            }
        }
    }

    /// Forgets every device (browsing stopped).
    pub(crate) fn clear(&self) {
        let gone: Vec<String> = {
            let mut peers = lock(&self.peers);
            let shown = visible(&peers);
            peers.clear();
            shown.into_iter().collect()
        };
        for instance in gone {
            self.mailbox.push(NodeEvent::PeerLost { instance });
        }
    }

    #[cfg(test)]
    pub(crate) fn get(&self, instance: &str) -> Option<DiscoveredPeer> {
        lock(&self.peers).get(instance).map(|s| s.peer.clone())
    }

    /// The records of the device behind `instance`: that record first, then
    /// the device's other records (same hint and name), newest first. Empty
    /// when `instance` is not known.
    pub(crate) fn same_device(&self, instance: &str) -> Vec<DiscoveredPeer> {
        let peers = lock(&self.peers);
        let Some(chosen) = peers.get(instance) else {
            return Vec::new();
        };
        let mut others: Vec<&Seen> = match group_key(&chosen.peer) {
            Some(key) => peers
                .values()
                .filter(|s| {
                    s.peer.instance != instance && group_key(&s.peer).as_ref() == Some(&key)
                })
                .collect(),
            None => Vec::new(),
        };
        others.sort_by_key(|s| std::cmp::Reverse(s.seq));
        std::iter::once(chosen.peer.clone())
            .chain(others.into_iter().map(|s| s.peer.clone()))
            .collect()
    }

    pub(crate) fn list(&self) -> Vec<NearbyPeer> {
        let trusted = (self.trusted)();
        let peers = lock(&self.peers);
        let shown = visible(&peers);
        let mut out: Vec<NearbyPeer> = peers
            .values()
            .filter(|s| shown.contains(&s.peer.instance))
            .map(|s| self.nearby(&s.peer, &trusted))
            .collect();
        out.sort_by(|a, b| {
            a.name
                .cmp(&b.name)
                .then_with(|| a.instance.cmp(&b.instance))
        });
        out
    }

    fn nearby(&self, p: &DiscoveredPeer, trusted: &[TrustedDevice]) -> NearbyPeer {
        NearbyPeer {
            instance: p.instance.clone(),
            name: p.name.as_str().to_owned(),
            fingerprint_hint: p.fp_hint.clone(),
            compatible: p.versions.iter().any(|v| SUPPORTED_VERSIONS.contains(v)),
            hint_alias: p
                .fp_hint
                .as_deref()
                .and_then(|h| single_trust_match(h, trusted))
                .and_then(|d| d.alias.as_ref().map(|a| a.as_str().to_owned())),
        }
    }
}

/// What makes two records one device: the same hint and the same name.
fn group_key(p: &DiscoveredPeer) -> Option<(String, String)> {
    p.fp_hint
        .as_ref()
        .map(|h| (h.clone(), p.name.as_str().to_owned()))
}

/// The listed records: every ungrouped record, and the newest of each group.
fn visible(peers: &HashMap<String, Seen>) -> HashSet<String> {
    let mut newest: HashMap<(String, String), &Seen> = HashMap::new();
    let mut shown = HashSet::new();
    for s in peers.values() {
        match group_key(&s.peer) {
            None => {
                shown.insert(s.peer.instance.clone());
            }
            Some(key) => {
                let keep = newest.get(&key).is_none_or(|n| s.seq > n.seq);
                if keep {
                    newest.insert(key, s);
                }
            }
        }
    }
    shown.extend(newest.into_values().map(|s| s.peer.instance.clone()));
    shown
}

/// The one trusted device whose fingerprint starts with `hint`.
pub(crate) fn single_trust_match<'a>(
    hint: &str,
    trusted: &'a [TrustedDevice],
) -> Option<&'a TrustedDevice> {
    let mut matches = trusted
        .iter()
        .filter(|d| d.fingerprint.to_full().starts_with(hint));
    let first = matches.next()?;
    matches.next().is_none().then_some(first)
}

/// The TXT entries and instance name for this device's advertisement.
pub(crate) fn service_ad(ad: &Advertisement) -> ServiceAd {
    ServiceAd {
        service_type: SERVICE_TYPE.to_owned(),
        instance: txt::random_label(),
        port: ad.port,
        txt: txt::build(ad)
            .into_iter()
            .map(|(key, value)| TxtEntry {
                key,
                value: value.into_bytes(),
            })
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mailbox::Next;
    use dropumi_domain::device::DeviceName;
    use dropumi_domain::identity::{Fingerprint, PublicKey};
    use dropumi_domain::time::Timestamp;
    use dropumi_domain::trust::PairingMethod;
    use std::time::{Duration, Instant};

    fn entry(k: &str, v: &[u8]) -> TxtEntry {
        TxtEntry {
            key: k.into(),
            value: v.to_vec(),
        }
    }

    fn table(trusted: Vec<TrustedDevice>) -> (Arc<PeerTable>, Arc<Mailbox>) {
        let mailbox = Arc::new(Mailbox::default());
        let t = PeerTable::new(
            Arc::clone(&mailbox),
            Box::new(move || trusted.clone()),
            false,
        );
        (t, mailbox)
    }

    fn events(m: &Mailbox) -> Vec<NodeEvent> {
        match m.next(Instant::now() + Duration::from_secs(10)) {
            Next::Deliver(b) => b,
            _ => Vec::new(),
        }
    }

    fn trusted(b: u8, alias: &str) -> TrustedDevice {
        TrustedDevice {
            fingerprint: Fingerprint::from_digest([b; 32]),
            public_key: Some(PublicKey::from_bytes([b; 32])),
            alias: Some(DeviceName::sanitize(alias)),
            method: PairingMethod::Sas,
            added_at: Timestamp(1),
            last_seen: None,
        }
    }

    #[test]
    fn browse_sink_parses_txt_with_infra_rules() {
        let (t, m) = table(Vec::new());
        let sink = t.sink();
        sink.resolved(
            "dropumi-0a0b0c0d".into(),
            vec![
                entry("v", b"1,2"),
                entry("n", b"Office\x07 PC"),
                entry("fp", b"ABCDEFG2"),
                entry("x", b"ignored"),
            ],
            vec!["192.168.1.20".into()],
            47_321,
        );
        let p = t.get("dropumi-0a0b0c0d").unwrap();
        assert_eq!(p.name.as_str(), "Office PC");
        assert_eq!(p.fp_hint.as_deref(), Some("ABCDEFG2"));
        assert_eq!(p.versions, vec![1, 2]);
        assert!(
            matches!(events(&m).as_slice(), [NodeEvent::PeerFound { peer }] if peer.compatible)
        );
    }

    #[test]
    fn invalid_utf8_txt_value_treated_as_empty() {
        let (t, _m) = table(Vec::new());
        t.sink().resolved(
            "dropumi-00000001".into(),
            vec![entry("n", &[0xff, 0xfe]), entry("fp", &[0xc3])],
            vec!["10.0.0.2".into()],
            1,
        );
        let p = t.get("dropumi-00000001").unwrap();
        assert_eq!(p.fp_hint, None);
        assert_eq!(p.name, DeviceName::sanitize(""));
    }

    #[test]
    fn ipv6_and_loopback_filtered() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        sink.resolved(
            "dropumi-00000002".into(),
            Vec::new(),
            vec!["::1".into(), "fe80::1".into(), "127.0.0.1".into()],
            1,
        );
        assert!(t.get("dropumi-00000002").is_none(), "no usable address");
        sink.resolved(
            "dropumi-00000003".into(),
            Vec::new(),
            vec!["fe80::1".into(), "192.168.0.9".into()],
            1,
        );
        assert_eq!(
            t.get("dropumi-00000003").unwrap().addrs,
            vec!["192.168.0.9".parse::<IpAddr>().unwrap()]
        );
    }

    #[test]
    fn peer_table_capped() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        for i in 0..(MAX_PEERS + 50) {
            sink.resolved(
                format!("dropumi-{i:08x}"),
                Vec::new(),
                vec!["10.0.0.2".into()],
                1,
            );
        }
        assert_eq!(t.list().len(), MAX_PEERS);
    }

    #[test]
    fn own_advertisement_not_listed_and_lost_removes_peer() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        t.add_own("dropumi-aaaaaaaa");
        sink.resolved(
            "dropumi-aaaaaaaa".into(),
            Vec::new(),
            vec!["10.0.0.2".into()],
            1,
        );
        assert!(t.list().is_empty());
        sink.resolved(
            "dropumi-bbbbbbbb".into(),
            Vec::new(),
            vec!["10.0.0.3".into()],
            1,
        );
        assert_eq!(t.list().len(), 1);
        sink.lost("dropumi-bbbbbbbb".into());
        assert!(t.list().is_empty());
    }

    /// Every event queued so far, oldest first.
    fn all_events(m: &Mailbox) -> Vec<NodeEvent> {
        // Deliveries are spaced out: each call looks a further hour ahead.
        static HOURS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        let mut out = Vec::new();
        loop {
            let hours = HOURS.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let later = std::time::Instant::now() + std::time::Duration::from_secs(3600 * hours);
            match m.next(later) {
                crate::mailbox::Next::Deliver(batch) => out.extend(batch),
                _ => return out,
            }
        }
    }

    fn record(
        sink: &BrowseSink,
        instance: &str,
        name: &str,
        hint: Option<&str>,
        ip: &str,
        port: u16,
    ) {
        let mut txt = vec![entry("n", name.as_bytes())];
        if let Some(h) = hint {
            txt.push(entry("fp", h.as_bytes()));
        }
        sink.resolved(instance.into(), txt, vec![ip.into()], port);
    }

    #[test]
    fn duplicates_of_one_device_collapse_to_the_newest() {
        let (t, m) = table(Vec::new());
        let sink = t.sink();
        record(
            &sink,
            "dropumi-00000001",
            "Studio Mac",
            Some("AAAAAAAA"),
            "10.0.0.2",
            47321,
        );
        record(
            &sink,
            "dropumi-00000002",
            "Studio Mac",
            Some("AAAAAAAA"),
            "10.0.0.2",
            50000,
        );
        let listed: Vec<String> = t.list().into_iter().map(|p| p.instance).collect();
        assert_eq!(
            listed,
            vec!["dropumi-00000002".to_owned()],
            "one row: the newest record"
        );
        let seen = all_events(&m);
        assert!(
            seen.iter().any(
                |e| matches!(e, NodeEvent::PeerLost { instance } if instance == "dropumi-00000001")
            ),
            "the replaced row is reported lost: {seen:?}"
        );
        // A send to the listed record also tries the device's older one.
        let records: Vec<(String, u16)> = t
            .same_device("dropumi-00000002")
            .into_iter()
            .map(|p| (p.instance, p.port))
            .collect();
        assert_eq!(
            records,
            vec![
                ("dropumi-00000002".to_owned(), 50000),
                ("dropumi-00000001".to_owned(), 47321)
            ]
        );
    }

    #[test]
    fn losing_the_newest_shows_the_older_again() {
        let (t, m) = table(Vec::new());
        let sink = t.sink();
        record(
            &sink,
            "dropumi-00000001",
            "Studio Mac",
            Some("AAAAAAAA"),
            "10.0.0.2",
            47321,
        );
        record(
            &sink,
            "dropumi-00000002",
            "Studio Mac",
            Some("AAAAAAAA"),
            "10.0.0.2",
            50000,
        );
        let _ = all_events(&m);
        sink.lost("dropumi-00000002".into());
        let seen = all_events(&m);
        assert!(seen.iter().any(
            |e| matches!(e, NodeEvent::PeerLost { instance } if instance == "dropumi-00000002")
        ));
        assert!(
            seen.iter()
                .any(|e| matches!(e, NodeEvent::PeerFound { peer } if peer.instance == "dropumi-00000001")),
            "the older record is listed again: {seen:?}"
        );
        let listed: Vec<String> = t.list().into_iter().map(|p| p.instance).collect();
        assert_eq!(listed, vec!["dropumi-00000001".to_owned()]);
    }

    #[test]
    fn no_hint_or_another_name_is_not_grouped() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        record(
            &sink,
            "dropumi-00000001",
            "Studio Mac",
            Some("AAAAAAAA"),
            "10.0.0.2",
            1,
        );
        record(
            &sink,
            "dropumi-00000002",
            "Living room",
            Some("AAAAAAAA"),
            "10.0.0.3",
            1,
        );
        record(&sink, "dropumi-00000003", "Studio Mac", None, "10.0.0.4", 1);
        record(&sink, "dropumi-00000004", "Studio Mac", None, "10.0.0.5", 1);
        assert_eq!(t.list().len(), 4);
        assert_eq!(
            t.same_device("dropumi-00000003").len(),
            1,
            "no hint: no other records"
        );
        assert!(t.same_device("dropumi-99999999").is_empty());
    }

    #[test]
    fn removed_own_instance_is_listed_again_only_after_remove_own() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        t.add_own("dropumi-aaaaaaaa");
        t.add_own("dropumi-aaaaaaaa");
        assert_eq!(lock(&t.own).len(), 1, "a name is kept once");
        t.remove_own("dropumi-aaaaaaaa");
        sink.resolved(
            "dropumi-aaaaaaaa".into(),
            Vec::new(),
            vec!["10.0.0.2".into()],
            1,
        );
        assert_eq!(
            t.list().len(),
            1,
            "a failed registration's name is not filtered"
        );
    }

    #[test]
    fn own_instances_cap_evicts_oldest() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        for i in 0..=OWN_INSTANCES_MAX {
            t.add_own(&format!("dropumi-{i:08x}"));
        }
        assert_eq!(lock(&t.own).len(), OWN_INSTANCES_MAX);
        // The oldest name was evicted; the newest is still filtered.
        sink.resolved(
            "dropumi-00000000".into(),
            Vec::new(),
            vec!["10.0.0.2".into()],
            1,
        );
        let newest = format!("dropumi-{OWN_INSTANCES_MAX:08x}");
        sink.resolved(newest, Vec::new(), vec!["10.0.0.3".into()], 1);
        let listed: Vec<String> = t.list().into_iter().map(|p| p.instance).collect();
        assert_eq!(listed, vec!["dropumi-00000000".to_owned()]);
    }

    /// An earlier process of this app advertised under a name this process
    /// never used (seen on a Galaxy after a restart). Its hint is ours.
    #[test]
    fn record_with_own_hint_is_never_listed() {
        let (t, _m) = table(Vec::new());
        let sink = t.sink();
        t.set_own_hint(Some("AAAAAAAA".into()));
        record(
            &sink,
            "dropumi-0f3a9f6a",
            "Maya's phone (old name)",
            Some("AAAAAAAA"),
            "10.0.0.5",
            47321,
        );
        record(
            &sink,
            "dropumi-00000002",
            "Studio Mac",
            Some("BBBBBBBB"),
            "10.0.0.2",
            47321,
        );
        let listed: Vec<String> = t.list().into_iter().map(|p| p.instance).collect();
        assert_eq!(listed, vec!["dropumi-00000002".to_owned()]);
    }

    #[test]
    fn setting_own_hint_drops_a_listed_row() {
        let (t, m) = table(Vec::new());
        let sink = t.sink();
        record(
            &sink,
            "dropumi-0f3a9f6a",
            "Maya's phone",
            Some("AAAAAAAA"),
            "10.0.0.5",
            47321,
        );
        assert_eq!(t.list().len(), 1);
        t.set_own_hint(Some("AAAAAAAA".into()));
        assert!(t.list().is_empty());
        let seen = all_events(&m);
        assert!(
            seen.iter().any(
                |e| matches!(e, NodeEvent::PeerLost { instance } if instance == "dropumi-0f3a9f6a")
            ),
            "the row is reported lost: {seen:?}"
        );
    }

    #[test]
    fn hint_alias_only_for_a_single_trust_match() {
        let one = trusted(1, "Studio Mac");
        let hint = one.fingerprint.hint();
        let (t, _m) = table(vec![one.clone()]);
        t.sink().resolved(
            "dropumi-00000004".into(),
            vec![entry("fp", hint.as_bytes())],
            vec!["10.0.0.4".into()],
            1,
        );
        assert_eq!(t.list()[0].hint_alias.as_deref(), Some("Studio Mac"));
        // Two trusted devices sharing the hint: no alias is suggested.
        let twin = TrustedDevice {
            alias: Some(DeviceName::sanitize("Twin")),
            ..one
        };
        assert!(single_trust_match(&hint, &[twin.clone(), twin]).is_none());
    }

    #[test]
    fn advertise_uses_random_instance() {
        let ad = Advertisement {
            name: DeviceName::sanitize("Phone"),
            fp_hint: "ABCDEFG2".into(),
            port: 47_321,
            versions: vec![1],
        };
        let (a, b) = (service_ad(&ad), service_ad(&ad));
        assert!(a.instance.starts_with("dropumi-"));
        assert_ne!(a.instance, b.instance);
        assert!(!a.instance.contains("Phone"));
        assert_eq!(a.service_type, SERVICE_TYPE);
        let keys: Vec<&str> = a.txt.iter().map(|e| e.key.as_str()).collect();
        assert_eq!(keys, vec!["v", "n", "fp"]);
    }
}
