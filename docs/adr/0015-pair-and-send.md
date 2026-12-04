# ADR-0015: Pair and send

- **Status:** Proposed
- **Date:** 2026-10-30
- **Amends:** ADR-0004 §2 (`receive` and PAIR intents) and §4 (Everyone mode never creates trust: still true; this adds a separate path)
- **Related:** ADR-0004, ADR-0005, ADR-0009, ADR-0012, ADR-0013, [`../protocol/v1.md`](../protocol/v1.md) §12.9, [`../protocol/threat-model.md`](../protocol/threat-model.md) G46 and R25

## Context

- Sending to a device that is not paired works only when the receiver has opened "Everyone · 10 min". Under the default, Paired only, the receiver refuses the sender before any code exists (ADR-0004 §4). Pairing first means opening "Pair a device" on both devices (ADR-0004 §2, ADR-0012), then sending. Users found that two-step flow confusing.
- The SAS shown during an unverified send is the same committed SAS as in pairing (v1 §11): one construction, the same nonces, 10^-6 per attempt. What a send lacks is a two-sided, explicit consent to store trust on the wire. PAIR has it (`PairResult`).
- The one-shot pairing window exists so that trust is only created at a moment a person chose (ADR-0004, G4). A pair request that reaches a receiver at any time it is receiving changes that: a stranger nearby can ask to pair whenever the app receives, and a user who taps through without comparing codes would trust them.

## Decision

**1. A third intent, `3` PAIR_TRANSFER ("pair and send"),** in the initiator's Hello (key 6). The SAS construction and the handshake are unchanged. After the Hello exchange:
1. **The initiator** shows the SAS ("Pair with ‹name› and send?").
   - A "no" or a 120 s timeout sends `Cancel USER` and reports `sas_rejected`, as for an unverified send (v1 §12.5).
   - A "yes" sends `PairResult{confirmed: true}`, then the Offer. File names are therefore never disclosed before the sender's SAS check.
2. **The receiver** shows one prompt: the SAS, the claimed name (as a claim), the display fingerprint and the files. The answers:
   - **Pair and accept:** the receiver stores trust (method `sas`), then sends `PairResult{true}` and `Accept`.
   - **Accept once:** sends `PairResult{false}` and `Accept`. It is offered only where a TRANSFER from this peer would have been authorized: Everyone mode (not expired), or a peer that is already trusted.
   - **Decline**, a timeout (the unverified-offer timeout), or a failed trust write: sends `PairResult{false}` and `Reject` (DECLINED or TIMEOUT).
3. **The initiator** stores trust iff it receives `PairResult{true}`, its own "yes" being implied by the Offer it sent. After `PairResult{true}` the receiver's next decision message MUST be `Accept`. The transfer then runs as with a paired peer.

**2. Authorization** (`domain::policy::authorize`), for PAIR_TRANSFER:

| Receiver | Result |
|---|---|
| mode `Off` | Deny (NOT_AUTHORIZED) |
| pair requests off | Deny (NOT_AUTHORIZED) |
| otherwise (TrustedOnly or Everyone; trusted or unverified peer) | Allow |

- **Consent:**
  - with accept mode `Never`, the receiver rejects at once;
  - otherwise it always asks, also for a trusted peer and with `AutoTrusted`.
  - A pair request is never accepted automatically.
- The pairing window (PAIR intent, ADR-0004 §2) is unchanged. `receive` still denies intent PAIR, and `pair --listen` denies PAIR_TRANSFER, as it denies TRANSFER.

**3. Limits against prompt spam** (on top of ADR-0005's admission limits):
- at most one pair request is in progress per receiver; another gets `Error BUSY`;
- after a pair request ends without trust (decline, timeout, sender's cancel, error), the same IP address gets `Error BUSY` for its PAIR_TRANSFER requests for 60 s.

**4. Defaults.**
- **The core:** pair requests are an option of the receive loop, off unless the caller turns them on.
- **The CLI:** `receive --pair-requests` turns them on (headless receivers stay strict), and `send --pair` makes a pair request when the receiver is not trusted.
- **The apps:** on by default, with the Settings switch "Let unpaired devices ask to pair". The apps send with "pair" to every device that is not paired.

**5. Older peers.** A receiver without this ADR finds intent 3 malformed (v1 §9.1) and closes the connection without a reply; no trust is created. The sender reports an end-of-stream before the receiver's Hello as `pair_request_unsupported` (exit code 7 in the CLI). Protocol v1 is a draft, so this is a v1 addition rather than a new version.

## Consequences

### Positive
- One action on each device: the sender taps Send, the receiver compares the code and taps "Pair and accept". The next transfer between the two needs no code.
- Trust is still created only after both people confirm the same committed SAS, and only on both sides together, as in PAIR.
- Manual pairing and the pairing window keep working unchanged.

### Pair again (apps, 2026-12-02)

- **The case:** one device removed the pairing and the other still has it. A send from the other device is refused
  with NOT_AUTHORIZED. The refusal is authentic: a paired send pins the full key before msg3.
- **How the apps recognise it:** the core reports no peer for this refusal, because the refusal takes the place of
  the responder's Hello. So the apps note, when the send starts, whether it pins a paired device: a nearby row whose
  hint names exactly one paired device (the core's own rule), or an address pinned to a paired fingerprint. Only a
  pinned send's NOT_AUTHORIZED offers Pair again. A plain send to a key that is not paired stops before msg3
  (UNVERIFIED_PEER), so it cannot get here.
- **The apps** then show "“‹name›” no longer trusts this device" with **Pair again**. Nothing happens until the user
  taps it.
- **The tap:**
  - removes the device locally;
  - resends the same files as a pair request, so the other person sees the usual pair-and-receive prompt and both
    compare the code.
- A second refusal shows the ordinary error, with no loop.
- The core is unchanged: PAIR_TRANSFER is still downgraded to TRANSFER for a responder the initiator trusts, so a
  paired peer cannot ask for a re-pair by itself.

### Negative
- While an app receives (the apps' default), any device nearby can make it show a pair request. A user who accepts without comparing codes trusts that device. The window no longer limits trust to a moment the user chose (R25).
- Mitigations:
  - the code must also match the sender's screen, which the user holds or sees;
  - the claimed name is labelled as a claim;
  - one request at a time and a 60 s cooldown per address;
  - a Settings switch;
  - the CLI default is off.
- A receiver that answers "Accept once" in Everyone mode has seen a pair request it did not want; the transfer then behaves as today's unverified transfer.

## Alternatives considered
- **Chaining in the sender's app only** (pair, then send): needs the receiver to open "Pair a device" first, so it does not remove the second step.
- **"Also pair" during an Everyone-mode send:** helps only receivers that already opened Everyone mode.
- **Turning an accepted Everyone transfer into trust:** rejected in ADR-0004 (one accepted file would become permanent trust without an explicit answer).
