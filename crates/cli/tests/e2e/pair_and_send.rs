// SPDX-License-Identifier: MPL-2.0
//! Pair and send between two processes (ADR-0015, v1 §12.9): `send --pair`
//! to `receive --pair-requests`. Trust is stored on both sides only when both
//! users confirmed the same code.

use crate::support::raw_peer::{RawIdentity, responder_without_pair_and_send};
use crate::support::*;

#[test]
fn pair_and_send_pairs_both_devices_then_sends_without_a_code() {
    let a = Device::new("Alice");
    let b = Device::new("Bob");
    let src = tempfile::tempdir().unwrap();
    let dst = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("first.txt"), b"paired and sent");
    let (mut rx, port) = receiver(&b, dst.path(), &["--pair-requests", "--once"]);
    let mut tx = sender(&a, std::slice::from_ref(&f), port, &["--pair"]);

    // The sender compares the code first; only then is the offer sent.
    let code_tx = tx.wait_event("sas")["code"].as_str().unwrap().to_owned();
    assert!(
        !rx.saw("offer_received"),
        "no offer before the sender's yes"
    );
    tx.cmd("confirm");
    let offer = rx.wait_event("offer_received");
    assert_eq!(offer["pair_request"], true);
    assert_eq!(offer["sas"].as_str().unwrap(), code_tx, "the same code");
    rx.cmd("pair");
    assert_eq!(tx.wait_exit(EXIT), 0, "{}", tx.stderr());
    assert_eq!(rx.wait_exit(EXIT), 0, "{}", rx.stderr());
    assert_eq!(sha256(&f), sha256(&dst.path().join("first.txt")));
    assert_eq!(a.trusted(), vec![b.fingerprint.clone()]);
    assert_eq!(b.trusted(), vec![a.fingerprint.clone()]);

    // Paired: the next transfer needs no code and no flag.
    let g = write(&src.path().join("second.txt"), b"no code now");
    let (mut rx, port) = receiver(&b, dst.path(), &["--accept", "trusted", "--once"]);
    let mut tx = sender(&a, std::slice::from_ref(&g), port, &[]);
    assert_eq!(tx.wait_exit(EXIT), 0, "{}", tx.stderr());
    assert_eq!(rx.wait_exit(EXIT), 0, "{}", rx.stderr());
    assert_eq!(sha256(&g), sha256(&dst.path().join("second.txt")));
}

#[test]
fn receiver_declining_a_pair_request_stores_nothing() {
    let a = Device::new("Alice");
    let b = Device::new("Bob");
    let src = tempfile::tempdir().unwrap();
    let dst = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("x.txt"), b"x");
    let (mut rx, port) = receiver(&b, dst.path(), &["--pair-requests", "--once"]);
    let mut tx = sender(&a, std::slice::from_ref(&f), port, &["--pair"]);
    tx.wait_event("sas");
    tx.cmd("confirm");
    rx.wait_event("offer_received");
    rx.cmd("reject");
    assert_eq!(tx.wait_exit(EXIT), 3, "rejected: {}", tx.stderr());
    rx.wait_exit(EXIT);
    assert!(a.trusted().is_empty());
    assert!(b.trusted().is_empty());
    assert!(!dst.path().join("x.txt").exists());
}

#[test]
fn sender_denying_the_code_sends_nothing() {
    let a = Device::new("Alice");
    let b = Device::new("Bob");
    let src = tempfile::tempdir().unwrap();
    let dst = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("x.txt"), b"x");
    let (mut rx, port) = receiver(&b, dst.path(), &["--pair-requests"]);
    let mut tx = sender(&a, std::slice::from_ref(&f), port, &["--pair"]);
    tx.wait_event("sas");
    tx.cmd("deny");
    assert_eq!(tx.wait_exit(EXIT), 6, "{}", tx.stderr());
    assert_eq!(tx.wait_event("failed")["code"], "sas_rejected");
    rx.cmd("quit");
    rx.wait_exit(EXIT);
    assert!(!rx.saw("offer_received"), "no offer reached the receiver");
    assert!(a.trusted().is_empty());
    assert!(b.trusted().is_empty());
}

#[test]
fn receiver_without_pair_requests_refuses_before_any_code() {
    let a = Device::new("Alice");
    let b = Device::new("Bob");
    let src = tempfile::tempdir().unwrap();
    let dst = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("x.txt"), b"x");
    let (mut rx, port) = receiver(&b, dst.path(), &[]);
    let mut tx = sender(&a, std::slice::from_ref(&f), port, &["--pair"]);
    assert_eq!(tx.wait_exit(EXIT), 6, "{}", tx.stderr());
    assert_eq!(tx.wait_event("failed")["code"], "not_authorized");
    assert!(!tx.saw("sas"), "an unauthorized sender never sees a code");
    rx.cmd("quit");
    rx.wait_exit(EXIT);
    assert!(b.trusted().is_empty());
}

#[test]
fn pairing_window_refuses_pair_and_send() {
    let a = Device::new("Alice");
    let b = Device::new("Bob");
    let src = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("x.txt"), b"x");
    let mut l = Proc::spawn(
        "pair-listen",
        b.config(),
        &args(&[
            "pair",
            "--listen",
            "--bind",
            "127.0.0.1",
            "--port",
            "0",
            "--no-mdns",
        ]),
    );
    let port = l.wait_event("listening")["port"].as_u64().unwrap() as u16;
    let mut tx = sender(&a, std::slice::from_ref(&f), port, &["--pair"]);
    assert_eq!(tx.wait_exit(EXIT), 6, "{}", tx.stderr());
    assert_eq!(tx.wait_event("failed")["code"], "not_authorized");
    assert_eq!(l.wait_exit(EXIT), 6, "{}", l.stderr());
    assert!(a.trusted().is_empty());
    assert!(b.trusted().is_empty());
}

#[test]
fn receiver_without_pair_and_send_is_reported_as_unsupported() {
    let a = Device::new("Alice");
    let src = tempfile::tempdir().unwrap();
    let f = write(&src.path().join("x.txt"), b"x");
    let (addr, old) = responder_without_pair_and_send(RawIdentity::new(0x51));
    let mut tx = sender(&a, std::slice::from_ref(&f), addr.port(), &["--pair"]);
    assert_eq!(tx.wait_exit(EXIT), 7, "{}", tx.stderr());
    assert_eq!(tx.wait_event("failed")["code"], "pair_request_unsupported");
    assert!(old.join().unwrap(), "the old responder read the Hello");
    assert!(a.trusted().is_empty());
}
