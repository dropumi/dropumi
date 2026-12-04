// SPDX-License-Identifier: MPL-2.0
//! Pair and send (ADR-0015, v1 §12.9): one session pairs the devices and
//! transfers the files. Trust is stored on both sides only when both users
//! confirmed the code; every other path stores nothing.

#![allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing
)]

mod support;

use std::time::Duration;

use dropumi_application::events::{AppEvent, TransferOutcome};
use dropumi_application::ports::{Decision, SasPurpose};
use dropumi_application::usecases::receive::ReceiveSummary;
use dropumi_domain::error::TransferError;
use dropumi_domain::policy::{AcceptMode, PolicyMode, TransferPolicy};
use dropumi_domain::time::Timestamp;
use dropumi_domain::transfer::RejectReason;
use support::*;
use tokio_util::sync::CancellationToken;

const DATA: &[u8] = b"pair and send";

/// Bob receives (Paired only unless `policy` says otherwise, pair requests
/// on); Alice sends `DATA` with pair and send. Neither trusts the other.
struct Run {
    out: Result<TransferOutcome, dropumi_application::usecases::UseCaseError>,
    sender_events: Vec<AppEvent>,
    receiver: Option<TransferOutcome>,
    receiver_events: Vec<AppEvent>,
    alice_trust: MemTrust,
    bob_trust: MemTrust,
    alice_ui: Scripted,
    bob_ui: Scripted,
    stored: usize,
}

async fn run(
    port: u16,
    bob_ui: Scripted,
    alice_ui: Scripted,
    configure: impl FnOnce(&mut ReceiverSetup, &mut SenderSetup),
) -> Run {
    let net = Net::new();
    let alice = identity(1, "Alice");
    let bob = identity(2, "Bob");
    let mut rx = ReceiverSetup::new(bob, MemTrust::default());
    rx.pair_requests = true;
    rx.interaction = bob_ui.clone();
    let source = MemSource::default();
    let paths = vec![source.add("/a/note.txt", DATA.to_vec())];
    let mut tx = SenderSetup::new(alice, MemTrust::default(), source);
    tx.pair = true;
    tx.interaction = alice_ui.clone();
    configure(&mut rx, &mut tx);
    let (bob_trust, alice_trust) = (rx.trust.clone(), tx.trust.clone());
    let handle = rx.start(&net, addr(port));
    let (out, sender_events) = tx
        .send(&net, to(port), paths, false, None, CancellationToken::new())
        .await;
    // A session that delivered an offer ends the `once` receiver by itself;
    // otherwise nothing will, so it is stopped.
    let reached_offer = matches!(
        out,
        Ok(TransferOutcome::Completed { .. }
            | TransferOutcome::CompletedWithFailures { .. }
            | TransferOutcome::Rejected { .. })
    );
    if !reached_offer {
        handle.cancel.cancel();
    }
    let (summary, receiver_events, sink) = finish(handle).await;
    let receiver = match summary.unwrap() {
        ReceiveSummary::Once(o) => Some(o),
        ReceiveSummary::Stopped => None,
    };
    Run {
        out,
        sender_events,
        receiver,
        receiver_events,
        alice_trust,
        bob_trust,
        alice_ui,
        bob_ui,
        stored: sink.stored().len(),
    }
}

fn paired_event(events: &[AppEvent]) -> bool {
    events.iter().any(|e| matches!(e, AppEvent::Paired { .. }))
}

#[tokio::test]
async fn both_confirm_pairs_both_sides_and_sends() {
    let r = run(
        9100,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::accept(),
        |_, _| {},
    )
    .await;
    assert!(
        matches!(
            r.out.unwrap(),
            TransferOutcome::Completed {
                files_stored: 1,
                ..
            }
        ),
        "sender"
    );
    assert!(r.receiver.unwrap().is_success(), "receiver");
    assert_eq!(r.stored, 1);
    assert_eq!(r.alice_trust.len(), 1, "the sender trusts the receiver");
    assert_eq!(r.bob_trust.len(), 1, "the receiver trusts the sender");
    assert!(paired_event(&r.sender_events));
    assert!(paired_event(&r.receiver_events));
    // One code prompt on the sender, one offer prompt with the code on the
    // receiver, and the same code on both.
    assert_eq!(
        *r.alice_ui.sas_purposes.lock().unwrap(),
        vec![SasPurpose::PairAndSend]
    );
    let offers = r.bob_ui.offers.lock().unwrap().clone();
    assert_eq!(offers.len(), 1);
    assert!(offers[0].pair_request);
    assert!(!offers[0].can_accept_once, "Paired only: no accept once");
    assert_eq!(
        offers[0].sas.unwrap().as_digits(),
        r.alice_ui.sas_seen.lock().unwrap()[0]
    );
}

#[tokio::test]
async fn sender_declining_the_code_sends_nothing_and_stores_nothing() {
    let r = run(
        9101,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::with(None, Some(false)),
        |_, _| {},
    )
    .await;
    assert!(
        matches!(
            r.out.unwrap(),
            TransferOutcome::Failed {
                error: TransferError::SasRejected,
                ..
            }
        ),
        "sender"
    );
    assert_eq!(
        r.bob_ui
            .offers_seen
            .load(std::sync::atomic::Ordering::SeqCst),
        0
    );
    assert_eq!(r.alice_trust.len(), 0);
    assert_eq!(r.bob_trust.len(), 0);
    assert_eq!(r.stored, 0);
}

#[tokio::test]
async fn receiver_declining_stores_nothing_on_either_side() {
    let r = run(
        9102,
        Scripted::with(Some(Decision::Reject(RejectReason::Declined)), Some(true)),
        Scripted::accept(),
        |_, _| {},
    )
    .await;
    assert!(
        matches!(r.out.unwrap(), TransferOutcome::Rejected { .. }),
        "sender"
    );
    assert_eq!(r.alice_trust.len(), 0);
    assert_eq!(r.bob_trust.len(), 0);
    assert!(!paired_event(&r.sender_events));
    assert!(!paired_event(&r.receiver_events));
    assert_eq!(r.stored, 0);
}

#[tokio::test]
async fn accept_once_in_everyone_mode_sends_without_trust() {
    let r = run(
        9103,
        Scripted::with(Some(Decision::Accept), Some(true)),
        Scripted::accept(),
        |rx, _| {
            rx.policy = TransferPolicy {
                mode: PolicyMode::Everyone {
                    until: Timestamp(10_000),
                },
                accept: AcceptMode::Prompt,
            };
        },
    )
    .await;
    assert!(r.out.unwrap().is_success());
    assert_eq!(r.stored, 1);
    assert!(r.bob_ui.offers.lock().unwrap()[0].can_accept_once);
    assert_eq!(r.alice_trust.len(), 0);
    assert_eq!(r.bob_trust.len(), 0);
}

#[tokio::test]
async fn accept_once_is_a_decline_where_a_plain_transfer_is_not_allowed() {
    let r = run(
        9104,
        Scripted::with(Some(Decision::Accept), Some(true)),
        Scripted::accept(),
        |_, _| {},
    )
    .await;
    assert!(
        matches!(
            r.out.unwrap(),
            TransferOutcome::Rejected {
                reason: RejectReason::Declined,
                ..
            }
        ),
        "Paired only receiver"
    );
    assert_eq!(r.stored, 0);
    assert_eq!(r.alice_trust.len(), 0);
    assert_eq!(r.bob_trust.len(), 0);
}

#[tokio::test]
async fn pair_requests_off_refuses_before_any_code() {
    let r = run(
        9105,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::accept(),
        |rx, _| rx.pair_requests = false,
    )
    .await;
    assert!(
        matches!(
            r.out.unwrap(),
            TransferOutcome::Failed {
                error: TransferError::NotAuthorized,
                ..
            }
        ),
        "sender"
    );
    assert!(
        r.alice_ui.sas_seen.lock().unwrap().is_empty(),
        "no code shown"
    );
    assert_eq!(
        r.bob_ui
            .offers_seen
            .load(std::sync::atomic::Ordering::SeqCst),
        0
    );
    assert_eq!(r.bob_trust.len(), 0);
}

#[tokio::test]
async fn never_accept_mode_rejects_a_pair_request_without_asking() {
    let r = run(
        9106,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::accept(),
        |rx, _| rx.policy.accept = AcceptMode::Never,
    )
    .await;
    assert!(matches!(r.out.unwrap(), TransferOutcome::Rejected { .. }));
    assert_eq!(
        r.bob_ui
            .offers_seen
            .load(std::sync::atomic::Ordering::SeqCst),
        0
    );
    assert_eq!(r.alice_trust.len(), 0);
    assert_eq!(r.bob_trust.len(), 0);
}

#[tokio::test]
async fn pair_request_from_a_trusted_sender_still_asks() {
    // Bob already trusts Alice (and accepts trusted senders automatically);
    // Alice does not trust Bob, so she asks to pair. Bob is asked anyway,
    // and may accept once because a plain transfer from Alice is allowed.
    let r = run(
        9107,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::accept(),
        |rx, _| rx.trust.add(&identity(1, "Alice"), "Alice"),
    )
    .await;
    assert!(r.out.unwrap().is_success());
    let offers = r.bob_ui.offers.lock().unwrap().clone();
    assert_eq!(offers.len(), 1, "never accepted automatically");
    assert!(offers[0].pair_request && offers[0].can_accept_once);
    assert_eq!(r.alice_trust.len(), 1);
    assert_eq!(r.bob_trust.len(), 1);
}

#[tokio::test]
async fn trusted_receiver_gets_a_plain_transfer() {
    let r = run(
        9108,
        Scripted::with(Some(Decision::Accept), Some(true)),
        Scripted::accept(),
        |rx, tx| {
            rx.trust.add(&identity(1, "Alice"), "Alice");
            tx.trust.add(&identity(2, "Bob"), "Bob");
        },
    )
    .await;
    assert!(r.out.unwrap().is_success());
    assert!(r.alice_ui.sas_seen.lock().unwrap().is_empty(), "no code");
    assert_eq!(
        r.bob_ui
            .offers_seen
            .load(std::sync::atomic::Ordering::SeqCst),
        0,
        "auto-accepted as a plain trusted transfer"
    );
    assert!(!paired_event(&r.sender_events));
}

#[tokio::test(start_paused = true)]
async fn a_declined_pair_request_cools_its_address_down() {
    let net = Net::new();
    let alice = identity(1, "Alice");
    let bob = identity(2, "Bob");
    let mut rx = ReceiverSetup::new(bob, MemTrust::default());
    rx.pair_requests = true;
    rx.once = false;
    rx.interaction = Scripted::with(Some(Decision::Reject(RejectReason::Declined)), Some(true));
    let handle = rx.start(&net, addr(9109));
    let source = MemSource::default();
    let path = source.add("/a/note.txt", DATA.to_vec());
    let mut tx = SenderSetup::new(alice, MemTrust::default(), source);
    tx.pair = true;
    let send = async || {
        tx.send(
            &net,
            to(9109),
            vec![path.clone()],
            false,
            None,
            CancellationToken::new(),
        )
        .await
        .0
        .unwrap()
    };
    assert!(matches!(send().await, TransferOutcome::Rejected { .. }));
    assert!(
        matches!(
            send().await,
            TransferOutcome::Failed {
                error: TransferError::Busy,
                ..
            }
        ),
        "the same address within 60 s"
    );
    tokio::time::sleep(Duration::from_secs(61)).await;
    assert!(
        matches!(send().await, TransferOutcome::Rejected { .. }),
        "asked again after the cooldown"
    );
    handle.cancel.cancel();
    let _ = finish(handle).await;
}

#[tokio::test]
async fn receiver_store_failure_answers_no_and_the_sender_stores_nothing() {
    let r = run(
        9110,
        Scripted::with(Some(Decision::AcceptAndPair), Some(true)),
        Scripted::accept(),
        |rx, _| {
            rx.trust
                .fail_upsert
                .store(true, std::sync::atomic::Ordering::SeqCst);
        },
    )
    .await;
    assert!(
        matches!(
            r.out.unwrap(),
            TransferOutcome::Rejected {
                reason: RejectReason::Declined,
                ..
            }
        ),
        "sender"
    );
    assert!(
        matches!(
            r.receiver,
            Some(TransferOutcome::Failed {
                error: TransferError::Storage(_) | TransferError::Internal(_),
                ..
            })
        ),
        "receiver: {:?}",
        r.receiver
    );
    assert_eq!(r.alice_trust.len(), 0, "the sender got PairResult false");
    assert_eq!(r.bob_trust.len(), 0);
    assert_eq!(r.stored, 0);
}
