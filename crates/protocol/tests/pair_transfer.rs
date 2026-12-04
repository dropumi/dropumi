// SPDX-License-Identifier: MPL-2.0
//! Pair-and-send sessions (v1 §12.9, ADR-0015): the order of PairResult,
//! Offer and decision on both machines, and every message out of order.

#![allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::panic,
    clippy::indexing_slicing
)]

use dropumi_domain::transfer::{FileEntry, RejectReason, TransferId, TransferRequest};
use dropumi_protocol::ProtocolError;
use dropumi_protocol::frame::Frame;
use dropumi_protocol::message::{Message, encode};
use dropumi_protocol::session::{ReceiverEvent, ReceiverMachine, SenderEvent, SenderMachine};

fn enc(m: &Message) -> Vec<u8> {
    let mut b = Vec::new();
    encode(m, &mut b).unwrap();
    b
}

fn request() -> TransferRequest {
    TransferRequest::new(
        TransferId::from_bytes([7; 16]),
        vec![FileEntry {
            name: "a.txt".into(),
            size: 3,
            media_type: None,
            modified: None,
        }],
    )
    .unwrap()
}

fn feed(r: &mut ReceiverMachine, m: &Message) -> Result<bool, ProtocolError> {
    r.on_frame(Frame::Control(&enc(m)))
        .map(|e| matches!(e, ReceiverEvent::OfferReady(_)))
}

/// A sender and receiver with the pairing confirmation and the offer
/// delivered: the receiver awaits its user's decision.
fn offered() -> (SenderMachine, ReceiverMachine) {
    let mut s = SenderMachine::new_pair_transfer(request());
    let mut r = ReceiverMachine::new_pair_transfer();
    let confirm = s.confirm_pairing().unwrap();
    assert_eq!(confirm, Message::PairResult { confirmed: true });
    assert_eq!(
        r.on_frame(Frame::Control(&enc(&confirm))).unwrap(),
        ReceiverEvent::PairingConfirmed
    );
    let mut ready = false;
    for m in s.offer().unwrap() {
        ready = feed(&mut r, &m).unwrap();
    }
    assert!(ready);
    (s, r)
}

#[test]
fn pair_and_accept_runs_pair_result_then_accept() {
    let (mut s, mut r) = offered();
    let yes = r.pair_result(true).unwrap();
    assert_eq!(
        s.on_message(yes).unwrap(),
        SenderEvent::PairResult { confirmed: true }
    );
    let accept = r.accept().unwrap();
    assert_eq!(s.on_message(accept).unwrap(), SenderEvent::Accepted);
    assert_eq!(s.next_file(), Some(0));
}

#[test]
fn accept_once_runs_pair_result_false_then_accept() {
    let (mut s, mut r) = offered();
    let no = r.pair_result(false).unwrap();
    assert_eq!(
        s.on_message(no).unwrap(),
        SenderEvent::PairResult { confirmed: false }
    );
    assert_eq!(
        s.on_message(r.accept().unwrap()).unwrap(),
        SenderEvent::Accepted
    );
}

#[test]
fn decline_runs_pair_result_false_then_reject() {
    let (mut s, mut r) = offered();
    s.on_message(r.pair_result(false).unwrap()).unwrap();
    let reject = r.reject(RejectReason::Declined).unwrap();
    assert_eq!(
        s.on_message(reject).unwrap(),
        SenderEvent::Rejected(RejectReason::Declined)
    );
    assert!(s.is_done());
}

#[test]
fn pair_transfer_sender_never_offers_before_confirming() {
    let mut s = SenderMachine::new_pair_transfer(request());
    assert!(s.offer().is_err());
    s.confirm_pairing().unwrap();
    assert!(s.confirm_pairing().is_err(), "a second PairResult");
    s.offer().unwrap();
}

#[test]
fn plain_sender_has_no_pairing_step() {
    let mut s = SenderMachine::new(request());
    assert!(s.confirm_pairing().is_err());
    s.offer().unwrap();
}

#[test]
fn pair_transfer_receiver_refuses_an_offer_before_the_pair_result() {
    let s = &mut SenderMachine::new(request());
    let mut r = ReceiverMachine::new_pair_transfer();
    let offer = s.offer().unwrap();
    assert!(feed(&mut r, &offer[0]).is_err());
}

#[test]
fn pair_transfer_receiver_refuses_a_false_pair_result_from_the_sender() {
    let mut r = ReceiverMachine::new_pair_transfer();
    assert!(feed(&mut r, &Message::PairResult { confirmed: false }).is_err());
}

#[test]
fn pair_transfer_receiver_refuses_a_second_pair_result() {
    let mut r = ReceiverMachine::new_pair_transfer();
    feed(&mut r, &Message::PairResult { confirmed: true }).unwrap();
    assert!(feed(&mut r, &Message::PairResult { confirmed: true }).is_err());
}

#[test]
fn plain_receiver_refuses_a_pair_result() {
    let mut r = ReceiverMachine::new();
    assert!(feed(&mut r, &Message::PairResult { confirmed: true }).is_err());
}

#[test]
fn pair_transfer_receiver_cannot_decide_before_its_pair_result() {
    let (_, mut r) = offered();
    assert!(r.accept().is_err());
    assert!(r.reject(RejectReason::Declined).is_err());
}

#[test]
fn pair_transfer_receiver_cannot_reject_after_pairing() {
    let (_, mut r) = offered();
    r.pair_result(true).unwrap();
    assert!(r.pair_result(true).is_err(), "a second PairResult");
    assert!(r.reject(RejectReason::Declined).is_err());
    r.accept().unwrap();
}

#[test]
fn plain_receiver_sends_no_pair_result() {
    let mut s = SenderMachine::new(request());
    let mut r = ReceiverMachine::new();
    for m in s.offer().unwrap() {
        feed(&mut r, &m).unwrap();
    }
    assert!(r.pair_result(true).is_err());
    r.accept().unwrap();
}

#[test]
fn pair_transfer_sender_refuses_a_decision_without_a_pair_result() {
    let (mut s, mut r) = offered();
    r.pair_result(false).unwrap();
    let accept = r.accept().unwrap();
    let (mut s2, _) = offered();
    assert!(s2.on_message(accept.clone()).is_err());
    assert!(
        s.on_message(Message::Reject {
            transfer_id: TransferId::from_bytes([7; 16]),
            reason: RejectReason::Declined,
        })
        .is_err()
    );
}

#[test]
fn pair_transfer_sender_refuses_reject_after_a_true_pair_result() {
    let (mut s, _) = offered();
    s.on_message(Message::PairResult { confirmed: true })
        .unwrap();
    assert!(
        s.on_message(Message::Reject {
            transfer_id: TransferId::from_bytes([7; 16]),
            reason: RejectReason::Declined,
        })
        .is_err()
    );
}

#[test]
fn pair_transfer_sender_refuses_a_second_pair_result() {
    let (mut s, _) = offered();
    s.on_message(Message::PairResult { confirmed: false })
        .unwrap();
    assert!(
        s.on_message(Message::PairResult { confirmed: false })
            .is_err()
    );
}

#[test]
fn plain_sender_refuses_a_pair_result() {
    let mut s = SenderMachine::new(request());
    s.offer().unwrap();
    assert!(
        s.on_message(Message::PairResult { confirmed: true })
            .is_err()
    );
}

#[test]
fn pair_transfer_cancel_and_error_still_end_both_machines() {
    let (mut s, _) = offered();
    assert!(matches!(
        s.on_message(Message::Cancel {
            reason: dropumi_domain::transfer::CancelReason::User
        })
        .unwrap(),
        SenderEvent::PeerCancelled(_)
    ));
    let mut r = ReceiverMachine::new_pair_transfer();
    assert!(matches!(
        r.on_frame(Frame::Control(&enc(&Message::Cancel {
            reason: dropumi_domain::transfer::CancelReason::User
        })))
        .unwrap(),
        ReceiverEvent::PeerCancel(_)
    ));
}
