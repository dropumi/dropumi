# ADR-0016: Release criteria

- **Status:** Proposed
- **Date:** 2026-12-02
- **Related:** ADR-0002, ADR-0005, ADR-0010, ADR-0012, ADR-0013, [`../testing.md`](../testing.md),
  [`../protocol/threat-model.md`](../protocol/threat-model.md), [`../../SECURITY.md`](../../SECURITY.md),
  [`../../CHANGELOG.md`](../../CHANGELOG.md)

## Context

- Dropumi has no releases. README and SECURITY.md say "Pre-alpha. Protocol and implementation are unaudited. Do not use for
  sensitive data yet." Nothing written defines what must be true before that changes.
- **State on 2026-12-02:**
  - The core, the CLI, the FFI and the native Apple and Android apps live in a chain of open pull requests (#5, #6, #7,
    #12, #13). None is merged into `main`.
  - Protocol v1 is a draft (ADR-0005, "Accepted (draft protocol)").
  - Neither Dropumi nor `snow` has had an independent security review (ADR-0002).
  - **CI:** every job was green on all five pull requests on 2026-12-03, including `apple (app)` on the iOS simulator
    and the workspace tests on Ubuntu 26.04.1 x64, macOS 27.0.1 arm64 and Windows Server 2025 x64 (`docs/testing.md`).
- **Evidence so far** (run [2026-12-02-01](../device-tests/runs/2026-12-02-01.md)):
  - The apps' real core against the CLI passed on one Galaxy A54 (Android 17), one Mac (macOS 27.2.1) and one iPhone 15
    (iOS 27.2.1).
  - The manual device matrix has not been run since milestone 2.
  - The Android app declares `minSdk = 26`, but no real device below Android 16 has been tested.
- **Open problems:**
  - Android background receiving (milestone 2c-2) is not implemented.
  - One device's sends once timed out for about 15 minutes, cause not established (run 2026-12-02-01, Finding 2).
  - The iOS app's menu has two ⌘O shortcuts (run 2026-12-02-01, Finding 6).
- **An Expo Exact version of the apps exists only as a spike, outside this repository.** It depends on local patches to
  Exact (the Android build and manifest, iOS file sharing).
- **Security response:** RUSTSEC-2026-0626 (`snow`) was found by CI's `cargo-deny` job and fixed the same day. That path
  works, but there is no written process yet for shipping a fix to users once apps are in stores.

## Decision

Dropumi is released in **four stages**. A stage starts only when every gate below it is met **for the exact commit
being shipped**. Each gate's evidence is recorded in `docs/testing.md` or a device-test run file, using the evidence
labels from the ADR index. No stage may describe a platform as "supported" (AGENTS.md §10).

### What ships

- The **native apps** (SwiftUI for iPhone, iPad and Mac, ADR-0012; Kotlin and Compose for Android phones and tablets,
  ADR-0013) and the `dropumi` CLI.
- **The Expo Exact apps do not ship.** They may return through a new ADR, once they need no patched framework and meet
  the same gates.
- **Version numbers:** the first public release is `0.1.0`, following the CHANGELOG policy. App, CLI and workspace
  crate versions match. The wire protocol is versioned separately.

### Stage 0: pre-alpha (now)

- No builds are distributed outside the maintainers.

### Stage 1: closed beta

TestFlight internal testing and Google Play internal testing, invited testers only.

1. **CI:**
   - every required job in `.github/workflows/ci.yml` is green on `main` at the release commit;
   - `cargo deny --locked check` passes;
   - no open code-scanning alert of severity *high* or *critical*, unless it is dismissed in GitHub with a written
     reason.
2. **Merged:** the PR chain (#5, #6, #7, #12, #13) is merged into `main` by the maintainers.
3. **Device evidence:** on the release commit, `Automated test passed` on at least one real device per shipped OS,
   using the interop lanes (`scripts/android/interop.sh`, `scripts/apple/interop.sh apple_macos_`,
   `apple_ios_device_`) and the device-to-device lane (`scripts/devices/interop.sh`).
   The UI state tests also pass on real hardware on the release commit, because CI runs only the functional tests:
   `scripts/apple/ui-tests.sh --iphone <UDID> --mac` and `scripts/android/ui-tests.sh` on a real phone. They include
   the consent and code-screen tests.
4. **Known issues:** listed in the beta notes, each with its evidence and workaround: no background receiving on
   Android, the unexplained timeout, and anything new.
5. **Signing:** release signing keys exist, are stored outside the repository, and two maintainers can reach them.
   Nothing about them is committed.
6. **Privacy:** a privacy policy that matches the code (no accounts, no telemetry, no network traffic beyond the LAN
   peer and mDNS; AGENTS.md §7). It is linked from the store entries.

### Stage 2: open beta

Public TestFlight link and Google Play open testing.

1. Everything in stage 1.
2. **An independent security review** of protocol v1 and its implementation:
   - the handshake and record layer;
   - the committed SAS and pairing (including pair and send, ADR-0015);
   - trust policy;
   - receiver filesystem safety;
   - the FFI boundary and the apps' consent screens.

   The report is received. Every *critical* and *high* finding is fixed, with a regression test named in the threat
   model.
3. **Protocol v1 frozen:**
   - ADR-0005 moves from "Accepted (draft protocol)" to "Accepted";
   - `docs/protocol/v1.md` drops its draft marker;
   - any later wire change needs a new protocol version.
4. **Manual device matrix:** run on the release commit (`docs/device-tests/`), with `Manual device test passed` for
   each core flow: pair, send both ways, decline, cancel, Pair again, and the received-files actions. At least one
   device per shipped OS major version.
5. **Lowest supported OS versions:** each one declared (`minSdk`, `deploymentTarget`) is either tested on a real
   device at that version or raised to the lowest version that was tested.
6. **The unexplained timeout:** either explained and fixed, or recorded as a known issue with the evidence from
   `TransferResult.attempts`.
7. **Accessibility:** the audit findings recorded for the apps are fixed or accepted in writing.

### Stage 3: public `0.1.0`

App Store, Google Play, and CLI binaries on GitHub Releases.

1. Everything in stage 2, again on the release commit.
2. **Every review finding:** fixed, or accepted in writing with its residual risk added to the threat model. A summary
   of the review is published.
3. **Android background receiving (milestone 2c-2):** shipped, or the store text states clearly that receiving needs
   the app open.
4. **Security response, rehearsed once in beta:**
   - SECURITY.md names a contact and a response time;
   - a fix release goes from tag to both stores, with release notes.
5. **README and SECURITY.md:**
   - the pre-alpha warning is replaced by the release stage and what was reviewed;
   - limitations are stated plainly, per OS version, architecture and environment tested.
6. **Release artefacts:**
   - a signed git tag `v0.1.0`;
   - a CHANGELOG section for `0.1.0`;
   - CLI binaries with published SHA-256 checksums.

### Open questions (decided before this ADR is accepted)

- Who performs the security review, its scope and its budget.
- Which iPad and Android tablet models count as a "device per shipped OS major version".
- Whether the Mac app ships in the Mac App Store, as a notarized download, or both.
- Whether the CLI ships for Windows and Linux in `0.1.0`. Today: on Windows and Linux the CLI has run only in CI (workspace tests on loopback) and, for Linux, in a container.

## Implementation

(Once accepted.) The gates map to:
- CI: `.github/workflows/ci.yml`, `deny.toml`, code scanning;
- device evidence: `docs/testing.md` and `docs/device-tests/runs/`;
- the review: the threat model's test column;
- release artefacts: CHANGELOG and tags.

A release checklist issue template could list the gates per stage; not written yet.

## Consequences

### Positive

- "Ready to release" becomes a checklist with evidence, not an opinion.
- Users of the first public build get a reviewed protocol and tested platforms, stated honestly.
- The security response path is exercised before it is needed in production.

### Negative

- The independent review is the critical path: it costs money and time and is outside the maintainers' control.
- Stage 2 requires real devices per OS major version, which the project does not own today.
- Freezing protocol v1 makes later wire improvements need a version bump.

## Alternatives considered

- **Ship a public beta now, with a warning:** rejected. Unaudited encryption, offered to strangers, invites reliance the
  project cannot back up (README's own warning).
- **One gate, "audit, then release":** rejected. It hides the store, signing, privacy and device-evidence work, which
  can run in parallel with the review.
- **Ship the Expo Exact apps:** rejected for now. They depend on local patches to Exact and are not in this repository.
