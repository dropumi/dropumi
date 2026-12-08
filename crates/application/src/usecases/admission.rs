// SPDX-License-Identifier: MPL-2.0
//! Connection admission: bounded unauthenticated and authenticated work.
//!
//! - at most 16 unauthenticated connections, 4 per remote IP (excess
//!   connections are dropped immediately, without a queue);
//! - at most 4 authenticated sessions (excess get `BUSY` at the preamble);
//! - at most 1 active session per peer fingerprint (excess get `BUSY`);
//! - at most 1 pair-and-send request at a time, and none from an IP address
//!   whose last request ended without trust in the past 60 s (excess get
//!   `BUSY`; v1 §12.9).
//!
//! Permits release their slot when dropped.

use std::collections::{HashMap, HashSet};
use std::net::IpAddr;
use std::sync::{Arc, Mutex, PoisonError};

use tokio::time::Instant;

use dropumi_domain::identity::Fingerprint;

use crate::config::AdmissionLimits;

#[derive(Debug, Default)]
struct State {
    preauth: usize,
    per_ip: HashMap<IpAddr, usize>,
    sessions: usize,
    fingerprints: HashSet<Fingerprint>,
    pair_request_active: bool,
    /// IP addresses refused pair requests until the given time.
    pair_cooldowns: HashMap<IpAddr, Instant>,
}

/// At most this many addresses wait out a pair-request cooldown; once full,
/// every new address is refused until one expires (fails closed).
const MAX_PAIR_COOLDOWNS: usize = 1024;

/// Shared admission state.
#[derive(Debug, Clone)]
pub struct Admission {
    state: Arc<Mutex<State>>,
    limits: AdmissionLimits,
}

impl Admission {
    /// New, empty admission state.
    #[must_use]
    pub fn new(limits: AdmissionLimits) -> Self {
        Self {
            state: Arc::new(Mutex::new(State::default())),
            limits,
        }
    }

    fn with<R>(&self, f: impl FnOnce(&mut State) -> R) -> R {
        let mut guard = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        f(&mut guard)
    }

    /// Admits an unauthenticated connection from `ip`, if a slot is free.
    #[must_use]
    pub fn try_preauth(&self, ip: IpAddr) -> Option<PreAuthPermit> {
        let ok = self.with(|s| {
            let per_ip = s.per_ip.get(&ip).copied().unwrap_or(0);
            if s.preauth >= self.limits.preauth_global || per_ip >= self.limits.preauth_per_ip {
                return false;
            }
            s.preauth += 1;
            s.per_ip.insert(ip, per_ip + 1);
            true
        });
        ok.then(|| PreAuthPermit {
            admission: self.clone(),
            ip,
        })
    }

    /// Whether every session slot is taken.
    #[must_use]
    pub fn sessions_full(&self) -> bool {
        self.with(|s| s.sessions >= self.limits.sessions)
    }

    /// Admits an authenticated session for `fp`, if a slot is free and the
    /// fingerprint has no active session.
    #[must_use]
    pub fn try_session(&self, fp: Fingerprint) -> Option<SessionPermit> {
        let ok = self.with(|s| {
            if s.sessions >= self.limits.sessions || s.fingerprints.contains(&fp) {
                return false;
            }
            s.sessions += 1;
            s.fingerprints.insert(fp);
            true
        });
        ok.then(|| SessionPermit {
            admission: self.clone(),
            fp,
        })
    }

    /// Admits a pair-and-send request from `ip`: none may be running, and
    /// `ip` must not be cooling down after a request that ended without
    /// trust.
    #[must_use]
    pub fn try_pair_request(&self, ip: IpAddr) -> Option<PairRequestPermit> {
        let now = Instant::now();
        let ok = self.with(|s| {
            s.pair_cooldowns.retain(|_, until| *until > now);
            if s.pair_request_active
                || s.pair_cooldowns.contains_key(&ip)
                || s.pair_cooldowns.len() >= MAX_PAIR_COOLDOWNS
            {
                return false;
            }
            s.pair_request_active = true;
            true
        });
        ok.then(|| PairRequestPermit {
            admission: self.clone(),
            ip,
            paired: false,
        })
    }
}

/// The one running pair-and-send request. Dropped without
/// [`PairRequestPermit::paired`], its address cools down.
#[derive(Debug)]
pub struct PairRequestPermit {
    admission: Admission,
    ip: IpAddr,
    paired: bool,
}

impl PairRequestPermit {
    /// The request ended with trust on this side: no cooldown.
    pub fn paired(&mut self) {
        self.paired = true;
    }
}

impl Drop for PairRequestPermit {
    fn drop(&mut self) {
        let (ip, paired) = (self.ip, self.paired);
        let until = Instant::now() + self.admission.limits.pair_request_cooldown;
        self.admission.with(|s| {
            s.pair_request_active = false;
            if !paired && s.pair_cooldowns.len() < MAX_PAIR_COOLDOWNS {
                s.pair_cooldowns.insert(ip, until);
            }
        });
    }
}

/// An unauthenticated connection slot.
#[derive(Debug)]
pub struct PreAuthPermit {
    admission: Admission,
    ip: IpAddr,
}

impl Drop for PreAuthPermit {
    fn drop(&mut self) {
        let ip = self.ip;
        self.admission.with(|s| {
            s.preauth = s.preauth.saturating_sub(1);
            if let Some(n) = s.per_ip.get_mut(&ip) {
                *n = n.saturating_sub(1);
                if *n == 0 {
                    s.per_ip.remove(&ip);
                }
            }
        });
    }
}

/// An authenticated session slot.
#[derive(Debug)]
pub struct SessionPermit {
    admission: Admission,
    fp: Fingerprint,
}

impl Drop for SessionPermit {
    fn drop(&mut self) {
        let fp = self.fp;
        self.admission.with(|s| {
            s.sessions = s.sessions.saturating_sub(1);
            s.fingerprints.remove(&fp);
        });
    }
}

#[cfg(test)]
mod tests {
    use std::net::Ipv4Addr;
    use std::time::Duration;

    use super::*;

    #[test]
    fn admission_limits_global_per_ip_and_session() {
        let a = Admission::new(AdmissionLimits::default());
        let ip = |n| IpAddr::V4(Ipv4Addr::new(10, 0, 0, n));
        // 4 per IP.
        let same: Vec<_> = (0..4).map(|_| a.try_preauth(ip(1)).unwrap()).collect();
        assert!(a.try_preauth(ip(1)).is_none(), "5th from one IP dropped");
        // 16 in total.
        let mut others: Vec<_> = (2..5)
            .flat_map(|n| (0..4).map(move |_| n))
            .map(|n| a.try_preauth(ip(n)).unwrap())
            .collect();
        assert_eq!(same.len() + others.len(), 16);
        assert!(a.try_preauth(ip(9)).is_none(), "17th dropped");
        others.pop();
        assert!(a.try_preauth(ip(9)).is_some(), "slot released on drop");
        drop(same);
        assert!(a.try_preauth(ip(1)).is_some());

        // 4 sessions; 1 per fingerprint.
        let fp = |b| Fingerprint::from_digest([b; 32]);
        let s1 = a.try_session(fp(1)).unwrap();
        assert!(
            a.try_session(fp(1)).is_none(),
            "same fingerprint twice is busy"
        );
        let _s2 = a.try_session(fp(2)).unwrap();
        let _s3 = a.try_session(fp(3)).unwrap();
        let _s4 = a.try_session(fp(4)).unwrap();
        assert!(a.sessions_full());
        assert!(a.try_session(fp(5)).is_none(), "5th session busy");
        drop(s1);
        assert!(!a.sessions_full());
        assert!(a.try_session(fp(1)).is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn one_pair_request_at_a_time() {
        let a = Admission::new(AdmissionLimits::default());
        let ip = |n| IpAddr::V4(Ipv4Addr::new(10, 0, 0, n));
        let mut first = a.try_pair_request(ip(1)).unwrap();
        assert!(
            a.try_pair_request(ip(2)).is_none(),
            "a second request is busy"
        );
        first.paired();
        drop(first);
        assert!(
            a.try_pair_request(ip(1)).is_some(),
            "a request that paired leaves no cooldown"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn pair_request_without_trust_cools_its_address_down() {
        let a = Admission::new(AdmissionLimits::default());
        let ip = |n| IpAddr::V4(Ipv4Addr::new(10, 0, 0, n));
        drop(a.try_pair_request(ip(1)).unwrap());
        assert!(a.try_pair_request(ip(1)).is_none(), "cooling down");
        drop(a.try_pair_request(ip(2)).unwrap());
        tokio::time::advance(Duration::from_secs(59)).await;
        assert!(a.try_pair_request(ip(1)).is_none(), "still cooling down");
        tokio::time::advance(Duration::from_secs(1)).await;
        assert!(a.try_pair_request(ip(1)).is_some(), "the cooldown expired");
    }

    #[tokio::test(start_paused = true)]
    async fn pair_cooldown_table_is_bounded_and_fails_closed() {
        let a = Admission::new(AdmissionLimits::default());
        for n in 0..MAX_PAIR_COOLDOWNS {
            let ip = IpAddr::V4(Ipv4Addr::from(u32::try_from(n).unwrap()));
            drop(a.try_pair_request(ip).unwrap());
        }
        let fresh = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 1));
        assert!(a.try_pair_request(fresh).is_none(), "full table refuses");
        tokio::time::advance(Duration::from_secs(60)).await;
        assert!(
            a.try_pair_request(fresh).is_some(),
            "expired entries free it"
        );
    }

    #[test]
    fn one_session_per_fingerprint_regardless_of_session_slots() {
        // Protocol v1 §17.2 fixes the per-fingerprint limit at 1; more
        // session slots must not loosen it.
        let a = Admission::new(AdmissionLimits {
            sessions: 8,
            ..AdmissionLimits::default()
        });
        let fp = |b| Fingerprint::from_digest([b; 32]);
        let first = a.try_session(fp(1)).unwrap();
        assert!(
            a.try_session(fp(1)).is_none(),
            "a second session for the same fingerprint is busy"
        );
        assert!(
            a.try_session(fp(2)).is_some(),
            "another fingerprint is admitted"
        );
        drop(first);
        assert!(
            a.try_session(fp(1)).is_some(),
            "the fingerprint is admitted again once its session ends"
        );
    }
}
