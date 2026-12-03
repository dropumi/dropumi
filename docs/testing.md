# Testing

How Dropumi is tested, how to run the tests, and exactly what has been verified where. Commands that mirror CI are in
[`development.md`](development.md).

## Current status

| Item | Result |
|---|---|
| Latest recorded run | macOS 27 arm64 (Apple M4 Pro), Rust 1.99.0, maintainer machine, 2026-10-14, on the final code of this milestone (the commits after the code commits change only CI configuration, documentation and the benchmark files) |
| `cargo test --workspace --all-features --locked` | **224 passed, 0 failed, 1 ignored** (the opt-in mDNS test). After the pairing fix found by the first Windows CI run (2026-10-15, macOS 27.0.1 arm64, Rust 1.93.0): **233 passed, 0 failed, 1 ignored**. After the per-fingerprint admission test (same day, machine and toolchain): **234 passed, 0 failed, 1 ignored**; after the Ctrl-C fix for discovery and name resolution: **236 passed, 0 failed, 1 ignored**; after the fixes for manual trust merges, configuration directory syncs and same-second source edits: **242 passed, 0 failed, 1 ignored**; after a configuration change saved without a confirmed directory sync became an applied change with a warning (`StoreError::NotDurable`): **248 passed, 0 failed, 1 ignored**; after the follow-ups (an identity reset checks `device.json` before it writes the key, a rejected trust merge writes nothing, the CLI warns before it re-reads and reports a saved change it cannot read back as saved) with their regression tests, the chmod regression test for source files and the `config` e2e test (same day, macOS 27.0.1 arm64, Rust 1.93.0): **258 passed, 0 failed, 1 ignored**; with the Android config lock: **260 passed, 0 failed, 1 ignored** |
| Two-process e2e suite | 37 passed, 1 ignored; green 3 times in a row (31.73 s, 31.64 s and 31.61 s). After the pairing fix: 38 passed, 1 ignored. With the `config` module: 39 passed, 1 ignored (32.05 s, in the 258-test run) |
| Opt-in mDNS e2e (`DROPUMI_TEST_MDNS=1`) | Passed on loopback in a separate local run (8.37 s) |
| Scripted terminal-mode smoke test | Passed on macOS 27 arm64 and in the Debian 12 aarch64 container (as root). A script (not in the repository) ran two `dropumi` processes, each on its own pseudo-terminal, and typed the answers: pairing with matching codes; a `y` typed before the first prompt did not answer it (the `n` typed at the prompt rejected the offer); a trusted transfer with equal SHA-256; `receive --accept trusted` without a prompt; Ctrl-C (exit 130); and a second Ctrl-C exiting at once while a silent connection held the graceful shutdown. A second script showed stray input answering a prompt in 5 of 5 tries before the terminal flush (macOS only: one run on the code without the flush) and in 0 of 5 after it (macOS and the container), both for a line typed before the first prompt and for a partial line typed before a later prompt |
| Linux, full workspace suite | **225 passed, 0 failed, 1 ignored** in a Debian 12 (bookworm) aarch64 container (Docker on the same machine, Rust 1.99.0, non-root user, `--no-fail-fast`), including the Linux-only `transfer::bounded_memory_independent_of_size` |
| Windows target | For `x86_64-pc-windows-gnu`, with MinGW in the Linux container image: `cargo clippy --workspace --all-targets -D warnings` (both feature sets) clean, and `cargo build --workspace --all-targets --all-features` compiled and linked. Nothing was run |
| GitHub Actions CI | **All jobs green** (CI run 46981092013 at `3d73a67`, 2026-12-02, Rust 1.100.1; MSRV job Rust 1.89.0). Workspace tests: Ubuntu 26.04.1 x64 **261 passed, 0 failed, 1 ignored**; macOS 27.0.1 arm64 **260 passed, 0 failed, 1 ignored**; Windows Server 2025 x64 **241 passed, 0 failed, 1 ignored**. Windows runs fewer tests than Unix. The runner rows below name the image of each job. |

Automated tests run both peers on one machine over loopback (`127.0.0.1`). Nothing has been tested between two real
devices.

## Running the tests

```sh
cargo test --workspace --all-features --locked                       # everything except the opt-in mDNS test
cargo test -p dropumi-cli --test e2e --locked                         # two-process e2e suite only
DROPUMI_TEST_MDNS=1 cargo test -p dropumi-cli --test e2e --all-features --locked -- --ignored mdns_
DROPUMI_TEST_LARGE_MIB=4096 cargo test -p dropumi-cli --test e2e --locked -- transfer::large_file_streaming
```

The tests never touch the real configuration: every process gets a temporary configuration directory and a temporary
receive directory.

## Test layers and counts

Counts are from the latest recorded run (`test result` lines of `cargo test`). The four library doc-test targets
contain no tests.

| Crate | Target | Kind | Passed | Ignored |
|---|---|---|---|---|
| `dropumi-domain` | `src/lib.rs` (unit) | Fingerprints, targets, candidate ranking, expectation rules, policy matrix, filename sanitizer fixtures (including truncation that cannot recreate reserved names and the HFS+ length bound), invisible-character stripping, default device names (each of the 65,536 random seeds gives a name target), transfer state machine | 28 | 0 |
| `dropumi-domain` | `tests/filename_props.rs` | proptest: sanitized names are safe for any input; collision suffixes stay bounded | 3 | 0 |
| `dropumi-domain` | `tests/name_props.rs` | proptest: device names and stripped text are safe, NFC, bounded and idempotent for any input | 3 | 0 |
| `dropumi-domain` | `tests/identity_props.rs` | proptest: fingerprint and key forms round-trip; fingerprint, key and target parsers never panic and classify consistently | 3 | 0 |
| `dropumi-protocol` | `src/lib.rs` (unit) | Strict CBOR codec, frames, messages, KATs (RFC 7748 X25519, fingerprint, commitment, SAS), record bounds and nonce exhaustion, receiver machine rejections, ignorable-message budget, sender FileAck rules, preamble | 42 | 0 |
| `dropumi-protocol` | `tests/codec_props.rs` | proptest: arbitrary and mutated input never panics; messages round-trip | 3 | 0 |
| `dropumi-protocol` | `tests/handshake.rs` | Noise XX happy path, tampering, replay, prologue mismatch, responder known before msg3, MitM gives independent SAS | 11 | 0 |
| `dropumi-protocol` | `tests/record.rs` | Bit flips, reordering, replay, truncation, poisoning, independent directions | 7 | 0 |
| `dropumi-protocol` | `tests/session_props.rs` | proptest: random input to the receiver machine never panics; valid sender traces are accepted | 2 | 0 |
| `dropumi-application` | `src/lib.rs` (unit) | I/O error mapping, admission limits (one session per fingerprint, whatever the number of session slots), path-free store-error log text, the merge rule of a manual trust add (a new entry; a paired entry keeps its key, method, dates and alias; an explicit alias wins) | 5 | 0 |
| `dropumi-application` | `tests/channel.rs` | Handshake over in-memory streams: pinning before msg3, busy and incompatible replies, oversized pre-auth input | 8 | 0 |
| `dropumi-application` | `tests/failures.rs` | Cancellation on both sides (synchronized on bytes written, not on sleeps), consent timeout, absolute offer deadline, idle timeout, write stall, storage errors not leaked, `discard` on every failure path, candidate order, CompleteAck deadline restarted by each FileAck and still firing without one, trust-store errors (lookup and last-seen update) logged without paths, cancellation while browsing (`discover` and `send` to a name both stop at once, `discover` without reporting peers) | 15 | 0 |
| `dropumi-application` | `tests/pairing.rs` | Both confirm, one denies, window closes, cancel while waiting for the peer's result; while the code prompt is open, the peer's "no", Cancel, Error, departure or second PairResult ends it at once, an early "yes" is kept, and an early "yes" followed by a local "no" or timeout stores nothing; a manual add of a paired device merges inside the store's write, without a separate lookup; a trust entry saved without a confirmed directory sync still completes the pairing, after a warning | 14 | 0 |
| `dropumi-application` | `tests/policy.rs` | Trusted-only refuses unknown senders, pair intent refused by `receive`, receiver declines, Everyone expiry, unverified offers always prompt, unverified senders must confirm the SAS | 6 | 0 |
| `dropumi-application` | `tests/transfer.rs` | Round trip, collisions, progress, source changed, write failure | 5 | 0 |
| `dropumi-infra` | `src/lib.rs` (unit) | Finalization without overwrite, symlinks, 0600/0700 modes, permission checks, stores and locking (a manual trust add racing a last-seen update keeps the update; a failed directory fsync after a config write, key creation or identity reset is reported as saved but not durable, while a failure before the rename stays an I/O error and changes nothing; a first run goes on with an identity saved without a confirmed directory sync; an identity reset with a corrupt or group-writable `device.json` fails and keeps the old key; a rejected trust merge writes nothing and is never reported as saved), a same-size source edit within the same second (size and full-resolution modification time; the test skips itself where the file system stores whole seconds), a chmod of a source file is not a source change, stale cleanup, collision probing bounded by a per-name hint and a probe cap, TCP fallback, TXT parsing; the Android config lock (`flock`) excludes a second holder and is the same lock as std `File::lock` | 47 | 0 |
| `dropumi-infra` | `tests/txt_props.rs` | proptest: untrusted mDNS TXT records never panic the parser; kept values are bounded and well-formed | 1 | 0 |
| `dropumi-cli` | `src/main.rs` (unit) | Argument matrix, exit-code table, control parsing and decisions bound to the waiting prompt, terminal prompts that ignore earlier lines, `terminal_safe`, NDJSON escaping, peer display, how a configuration write is reported (saved without a confirmed directory sync: the warning, then the re-read, exit 0; a saved change that cannot be read back: a failure that says it was saved, the warning still printed; any other store error: a failure); proptest: `terminal_safe` output is inert for any input | 18 | 0 |
| `dropumi-cli` | `tests/e2e/main.rs` | Two real `dropumi` processes on loopback, and configuration commands against a real configuration directory | 39 | 1 |
| **Total** | | | **260** | **1** |

Per crate: domain 37, protocol 65, application 53, infra 48, cli 57 (plus the ignored mDNS test).

End-to-end tests by module (`crates/cli/tests/e2e/`):

| Module | Tests | What they prove |
|---|---|---|
| `transfer` | 6 | Single file (SHA-256 equal); Unicode names, an empty file and duplicate names; 64 MiB streaming; 300 small files; existing files never overwritten; Everyone mode with matching codes on both sides |
| `policy` | 9 | Trusted-only refuses an unknown sender; receiver declines; `--accept never`; consent timeout; sender refuses an unverified receiver; `--expect-fingerprint` mismatch; sending by IP reports the actual authenticated peer and its local alias; a late `accept` never approves a later offer and a decision for another `transfer_id` is ignored; Ctrl-C (SIGINT) exits 130 (Unix) |
| `pairing` | 5 | Both confirm: mutual trust, then a trusted transfer; one denies: nothing stored; cancel during the code comparison: exit 4, and the other side's prompt ends with exit 6 without an answer, nothing stored; a name target with `--no-mdns` explains why it cannot be found (exit 2); ignorable messages around an early "yes" are skipped within the limit, and the peer's Cancel ends the prompt without a reply |
| `failure` | 7 | Cancel from either side; kill either side (`connection_lost`, partial files removed); connection refused (exit 5); a dead candidate is skipped; stale `.part` files cleaned at start |
| `security` | 11 | Wire capture has no plaintext (file content, file name, both device names, both static public keys); incompatible version; preamble tamper; recorded-session replay; ciphertext bit flip; malformed traffic matrix; wrong file hash; MitM relay refused by pinned trust; traversal and reserved names forged on the wire; an ignorable message during the consent prompt is skipped; a peer Error before the offer is reported with its own code |
| `discovery` | 0 (+1 ignored) | mDNS discovery and send by fingerprint prefix (opt-in) |
| `config` | 1 (Unix) | One process per command: with the configuration directory at 0300 (no directory sync possible), `identity reset --yes`, `trust add` and `trust remove` each exit 0 with the not-durable `warning` before their result; reset prints the new fingerprint, remove reports `existed: null`, and the changes are in place afterwards (skipped where a 0300 directory can still be opened, for example as root) |

### Platform-conditional tests

The counts above are from macOS. Some tests compile only on certain targets:

| Test | Compiled on | Status |
|---|---|---|
| `fs::receive_dir::tests::{received_file_mode_0600, symlink_at_final_name_not_followed, dangling_symlink_not_replaced}`, `fs::finalize::tests::{placeholder_fallback_never_overwrites, placeholder_removed_when_second_persist_fails}`, `store::identity_file::tests::{identity_created_0600_in_0700, identity_rejects_group_readable}`, `store::trust_file::tests::trust_store_rejects_group_writable`, `perms::tests::config_dir_rejects_world_writable`, `store::atomic::tests::{dir_sync_failure_reported, failure_before_rename_is_io}`, `store::identity_file::tests::{key_dir_sync_failure_reported, first_run_without_dir_sync_loads_the_new_identity}` (13 tests; the last four skip themselves when run as root, which bypasses directory permissions) | Unix | Ran on macOS 27 (the first 9 included in the 224; `dir_sync_failure_reported` and `key_dir_sync_failure_reported` in the 242 of the 2026-10-15 run on macOS 27.0.1, the other two in the 248 of the same day, not as root) |
| `store::identity_file::tests::{reset_with_insecure_device_file_keeps_the_key, reset_without_dir_sync_rotates_the_key}`, `store::trust_file::tests::rejected_merge_is_never_not_durable`, `fs::source::tests::metadata_only_change_is_not_a_source_change` (4 tests; `reset_without_dir_sync_rotates_the_key` and `rejected_merge_is_never_not_durable` skip themselves when run as root) | Unix | Ran on macOS 27.0.1 (included in the 258 of 2026-10-15, not as root) |
| `config::not_durable_changes_are_applied_with_a_warning` (e2e; skips itself where a 0300 directory can still be opened, for example as root) | Unix | Ran on macOS 27.0.1 (included in the 258, not as root; a separate run with the skip branch made to panic passed, so the skip was not taken) |
| `policy::ctrl_c_exits_130` (e2e; sends SIGINT with `kill`) | Unix | Ran on macOS 27 (included in the 224) |
| `fs::finalize::tests::{transient_access_denied_retried, windows_persistent_denied_fails_without_placeholder}` | Windows | Compiled and linked for `x86_64-pc-windows-gnu`; both passed on Windows Server 2025 x64 in CI (`test (windows-latest)`, CI run 46981092013 at `3d73a67`, 2026-12-02) |
| `transfer::bounded_memory_independent_of_size` (e2e; receiver peak `VmHWM` must grow by less than 16 MiB between a 16 MiB and a 256 MiB transfer) | Linux | Passed in the Debian 12 aarch64 container run and on Ubuntu 26.04.1 x64 in CI (`test (ubuntu-latest)`, CI run 46981092013 at `3d73a67`, 2026-12-02) |

## Harness design

### Application tests: in-memory doubles

`crates/application/tests/support/mod.rs` provides one double per port. The network is a map of
`tokio::io::duplex` pipes, so the real handshake, record layer and session machines run unchanged; only I/O is
replaced.

| Double | Replaces | Notes |
|---|---|---|
| `Net`, `FakeConnector`, `FakeListener` | `Connector`, `Listener` | Unknown address = connection refused; pipe size configurable (small pipes force write stalls) |
| `StaticDiscovery`, `NoAd` | `Discovery`, `AdHandle` | Fixed list of discovered peers |
| `PendingDiscovery` | `Discovery` | A browse that never completes; notifies the test when it starts (cancellation tests) |
| `MemSource`, `StallingReader` | `FileSource` | In-memory files; a reader that stops after N bytes |
| `MemSink`, `MemFile` | `FileSink`, `IncomingFile` | Fault injection (fail after N bytes with a chosen message, block writes); counts begin, commit, discard and directory syncs |
| `MemTrust`, `MemIdentity` | `TrustStore`, `IdentityStore` | `fail_*` switches make a lookup or a last-seen update fail; `upsert_not_durable` makes `upsert` store the entry, then report `NotDurable`; `upsert_with` merges under the mutex and never consults `fail_get` |
| `Scripted` | `Interaction` | Fixed decisions, never answers (consent and SAS timeouts), or answers the code after a delay (paused time) |
| `ManualClock` | `Clock` | Advanced by hand (Everyone expiry) |

Timeout tests use tokio's paused clock (`#[tokio::test(start_paused = true)]`), so they take no real time. Tests that
act in the middle of a transfer wait on `MemSink::wait_written` (bytes accepted by the sink) instead of sleeping.

### End-to-end tests: two real processes

`crates/cli/tests/e2e/` starts the real `dropumi` binary twice. Required tests use `--bind 127.0.0.1 --port 0
--no-mdns` and manual `--to 127.0.0.1:<port>` targets, so CI never depends on multicast.

| Module (`support/`) | Role |
|---|---|
| `proc.rs` | Spawns `dropumi --config-dir <temp> --json --control-stdin ...` with `DROPUMI_LOG=warn`; collects NDJSON events and stderr on reader threads; `wait_event`, `wait_where`, `cmd` and `cmd_for` (control commands, optionally bound to a `transfer_id`), `wait_exit`, `kill`, `interrupt` (SIGINT, Unix only); `Device` (temporary config dir with a named identity, trust helpers). |
| `files.rs` | Deterministic pseudo-random files; streaming SHA-256 (independent of the BLAKE3 used by the protocol); directory listings by name; `.part` detection. |
| `raw_peer.rs` | Blocking `std::net` peers built directly on `dropumi-protocol`: raw preambles, authenticated raw sessions that send forged names, wrong hashes, garbage records and malformed CBOR; a NO_COMMON_VERSION responder; an impostor responder that records whether the sender ever sent msg3. |
| `proxy.rs` | Transparent TCP proxy that captures both directions and can rewrite a prefix or flip one bit (tampering, replay, plaintext checks). |

Rules:
- **Synchronization is on NDJSON events and process exits, never on fixed delays.** Event waits block on the event
  channel up to a deadline (`wait_event`, `wait_where`, `wait_count`); after an exit, the harness reads stdout until the
  process closes it. Process exits and asynchronous `.part` cleanup are polled every 20 ms up to a deadline.
- **Portability:** compare file names (`saved_as`, directory listings), never full paths. Canonicalization differs
  between OSes (for example `/var` and `/private/var` on macOS).
- **Hostile input comes from the wire.** Reserved names, traversal attempts and bidirectional characters are forged by
  `raw_peer`; hostile files are never created on disk.
- **No retries** hide flaky tests. Deadlines: 30 s per awaited event, 60 s per process exit (longer for
  `large_file_streaming`, scaled by its size).

## Opt-in variables

| Variable | Effect | Default |
|---|---|---|
| `DROPUMI_TEST_MDNS=1` | Enables `discovery::mdns_discover_and_send_by_fingerprint` (also needs `--ignored`). It advertises and browses on loopback interfaces (`--mdns-loopback`), finds the receiver by its fingerprint hint and sends to it. | Off (the test is `#[ignore]`) |
| `DROPUMI_TEST_LARGE_MIB=<N>` | File size for `transfer::large_file_streaming`. | 64 |

## Time budgets

| Budget ([`AGENTS.md`](../AGENTS.md) §8) | Limit | Latest recorded |
|---|---|---|
| Unit and application tests together | < 30 s | Every non-e2e target reported at most 0.56 s (sum 1.86 s; compile time excluded). In the 242-test run: at most 2.92 s (`dropumi-infra` unit tests, mostly the 40-round trust-store race test), sum 4.45 s. In the 248-test run: at most 2.62 s (the same target), sum 4.06 s. In the 258-test run: at most 2.77 s (the same target), sum 4.26 s |
| End-to-end suite per OS | < 4 min | 31.61 to 31.73 s on macOS 27 arm64 (3 runs); 30.52 s in the Debian 12 aarch64 container (1 run). In CI (CI run 46981092013 at `3d73a67`, 2026-12-02): 30.66 s on Ubuntu 26.04.1 x64 (40 passed, 1 ignored), 32.14 s on macOS 27.0.1 arm64 (39 passed, 1 ignored), 32.60 s on Windows Server 2025 x64 (37 passed, 1 ignored) |
| Any single test | < 60 s | Not measured individually for the default suite; the e2e harness enforces a 60 s deadline per process. The slowest default test, `security::malformed_traffic_matrix`, took about 30 s alone. An opt-in `DROPUMI_TEST_LARGE_MIB=4096` run of `transfer::large_file_streaming` (debug build) passed in 40.07 s; an earlier 4 GiB run on the same machine took 61.12 s, above this budget, so the 4 GiB size can exceed it. The default size is 64 MiB |

## Status labels

Test status: `Automated test passed`, `Manual device test passed`, `Build verified only`, `Not tested`,
`Unsupported`. Capability research ([`feasibility.md`](feasibility.md)): `Documented capability - not tested`,
`Requires investigation`, `Unsupported`, `Not applicable`. A parenthesis adds the scope (for example "CLI, loopback,
local run"). No platform is ever labelled "supported".

## Platform verification matrix

| Platform or environment | What ran | Status |
|---|---|---|
| macOS 27 arm64 (Apple M4 Pro), Rust 1.99.0, maintainer machine | Full workspace test suite, e2e 3 times | Automated test passed (CLI, loopback, local run) |
| macOS 27 arm64, same machine | Opt-in mDNS e2e on loopback | Automated test passed (opt-in, loopback, local run on macOS 27) |
| Linux aarch64, Debian 12 (bookworm) container, Docker on the maintainer machine, Rust 1.99.0, non-root | Full workspace test suite (225 passed, including the Linux-only bounded-memory test) | Automated test passed (Linux aarch64 container, loopback, local run) |
| macOS 27 arm64, same machine | Scripted terminal-mode smoke test (pseudo-terminals; the script is not in the repository) | Automated test passed (scripted terminal-mode run, loopback, local run) |
| Linux aarch64, Debian 12 container (root), same machine | The same scripted terminal-mode smoke test and the stray-input check | Automated test passed (scripted terminal-mode run, loopback, local run) |
| Ubuntu 26.04.1 LTS x64 (GitHub runner `ubuntu-latest`, image `ubuntu26/20261129.15`) | `test (ubuntu-latest)`: 261 passed, 0 failed, 1 ignored | Automated test passed (CLI, loopback, CI run 46981092013 at `3d73a67`, 2026-12-02) |
| macOS 27.0.1 arm64 (GitHub runner `xcode-27`, image `xcode-27-arm64/20261123.0387`) | `test (xcode-27)`: 260 passed, 0 failed, 1 ignored | Automated test passed (CLI, loopback, CI run 46981092013 at `3d73a67`, 2026-12-02) |
| Windows Server 2025 Datacenter x64, 10.0.26100 (GitHub runner `windows-latest`, image `win25-vs2026/20261123.321`) | `test (windows-latest)`: 241 passed, 0 failed, 1 ignored | Automated test passed (CLI, loopback, CI run 46981092013 at `3d73a67`, 2026-12-02) |
| Windows x86_64 (`x86_64-pc-windows-gnu`, cross-compiled with MinGW in the Linux container) | `cargo clippy --all-targets -D warnings` (both feature sets) and `cargo build --all-targets --all-features` (compiled and linked); nothing run | Build verified only (cross-compiled and linked; not run) |
| MSRV 1.89 (GitHub runner `ubuntu-latest`, image `ubuntu26/20261122.9`) | `msrv`: `cargo check` with rustc 1.89.0 (the same check passed locally with `cargo +1.89.0` on the maintainer machine) | Build verified only (`cargo check`, CI run 46981092013 at `3d73a67`, 2026-12-02) |
| Android aarch64 (`aarch64-linux-android`) | Core library crates built locally with NDK 27.1 clang; CI job `build (aarch64-linux-android)` green (CI run 46981092013 at `3d73a67`, 2026-12-02, image `ubuntu26/20261129.15`). `cargo clippy -p dropumi-infra --all-targets --target aarch64-linux-android -D warnings` (both feature sets) clean. A scratch instrumented test (not committed) on the arm64-v8a emulators API 26, 28 and 36 (Android 8, 9 and 16, macOS host): the config lock first failed with "lock() not supported" (std has no `File::lock` on Android); with the `flock` path, identity creation, trust writes and two receives of the same name (`photo.jpg`, `photo (1).jpg`, bytes equal) passed, with no `SIGSYS` | Build verified only (core library crates); the scratch emulator run is a spike, not a committed test |
| iOS aarch64 (`aarch64-apple-ios`) | Core library crates built locally with the Xcode 27 SDK; CI job `build (aarch64-apple-ios)` green (CI run 46981092013 at `3d73a67`, 2026-12-02, image `xcode-27-arm64/20261123.0387`) | Build verified only (core library crates; no app, not run) |
| mDNS on a GitHub runner (`mdns-e2e (experimental)`, `ubuntu-latest`, `continue-on-error`) | Opt-in mDNS e2e: `discovery::mdns_discover_and_send_by_fingerprint` | Automated test passed (experimental job, one runner, CI run 46981092013 at `3d73a67`, 2026-12-02, image `ubuntu26/20261122.9`) |
| Real multi-device LAN or Wi-Fi | Nothing | Not tested |
| Desktop and mobile apps | Do not exist | Not implemented |

Other local checks on the same machine: `cargo +1.89.0 check --workspace --all-targets --all-features --locked`
(MSRV) finished; `RUSTDOCFLAGS="-D warnings" cargo doc --workspace --no-deps --all-features --locked` finished with
0 warnings; `cargo deny --locked check` passed (advisories, bans, licenses, sources; only duplicate-version warnings
for `cpufeatures`, `getrandom` and `syn`); `zizmor --offline` and actionlint 1.7.12 (the CI image, with shellcheck 0.11.0) reported no findings;
`scripts/ci/check-architecture.sh` passed; `cargo fmt --all --check` and `cargo clippy --workspace --all-targets
--locked -- -D warnings` (with `--all-features` and with `--no-default-features`) were clean; `cargo clippy -D warnings`
for `dropumi-infra` on `aarch64-linux-android` was clean; in the Linux container, `cargo clippy` for Linux and for
`x86_64-pc-windows-gnu` (both feature sets) was clean and the Windows build of all targets linked; actionlint ran from the CI job's pinned Docker image (with
shellcheck). The macOS checks ran on the final code; the container checks ran on code that differs from it only in one
comment line of `crates/cli/Cargo.toml`.

**Runner images.** `ubuntu-latest` and `windows-latest` are moving labels, and `xcode-27` is GitHub's hosted Xcode 27 image (macOS jobs moved to it on 2026-12-03: `macos-latest` had no Xcode 27 and often no free runner); the images above
are from the logs of green jobs in CI run 46981092013 at `3d73a67`, 2026-12-02. A later run may use newer images.

**mDNS on hosted runners is UNVERIFIED.** [actions/runner-images#10924](https://github.com/actions/runner-images/issues/10924)
is an open request to grant the Local Network permission on macOS 15 runners. A comment there from 2026-09-30 reports
an IPv4 mDNS send failure on a `macos-26` arm64 runner, with no Local Network privacy cause diagnosed. For this reason
the experimental job runs on `ubuntu-latest` only and is never a required check. Whether macOS Local Network privacy
applies to loopback traffic is also UNVERIFIED.

## Gaps and explicit deferrals

| Item | Status and reason |
|---|---|
| OS permission-prompt abstractions (spec §14) | Deferred. The CLI triggers no OS permission prompts; Local Network, Bluetooth and nearby-device permission ports arrive with the platform adapters. The key-file and config-directory permission tests stand in for now. |
| Real multi-device LAN or Wi-Fi | Not tested. No device lab in this milestone; all automated tests use loopback on one machine. |
| cargo-fuzz targets and golden handshake vectors | Deferred. Parsers, sanitizers and session machines have proptest coverage (`codec_props`, `session_props`, `filename_props`, `name_props`, `identity_props`, `txt_props`, and `output::tests::terminal_safe_output_is_inert` in the CLI) and the KATs pin fingerprint, commitment, SAS and X25519; there is no cargo-fuzz target and no recorded full-handshake transcript. |
| Bounded-memory test | Linux only (reads `/proc/<pid>/status`). Passed in a Debian 12 aarch64 container and in CI on Ubuntu 26.04.1 x64. It checks the receiver's peak only. The macOS evidence is the measured peak RSS from the loopback benchmark ([`ARCHITECTURE.md`](../ARCHITECTURE.md#7-memory)). |
| Windows finalization retries | The two Windows-only finalize tests above passed in CI on Windows Server 2025 x64. Real antivirus or indexer locks are Not tested. |
| Windows temp-file deletion retry (`remove_with_retry`, errors 5 and 32) | No test: it needs a real sharing violation on Windows. |
| Windows: input typed before a terminal prompt | Not flushed on Windows (flushing the console input buffer needs an unsafe system call), so a line typed before a prompt can answer it there. On Unix the terminal is flushed before every prompt. Not covered by a test in the repository; the Unix behaviour was checked by the scripted runs on macOS 27 arm64 and in the Debian 12 aarch64 container. |
| Pairing with ignorable messages while waiting for the peer's PairResult | No test: the e2e raw peer cannot pair yet. |
| A second Ctrl-C exits at once | No test in the repository; checked by the scripted terminal-mode runs (`e2e policy::ctrl_c_exits_130` covers one Ctrl-C). |
| Ctrl-C during `dropumi discover` or while `send` browses for a name target | No e2e test: the process gives no signal that the browse has started, and mDNS e2e tests are opt-in. The use cases are covered by `failures::cancel_stops_discover_without_reporting_peers` and `failures::cancel_while_resolving_a_name_stops_send`. A manual run on macOS 27.0.1 arm64 (SIGINT one second into `discover --timeout-ms 600000` and `send --to Bob --discover-timeout-ms 600000`) exited 130 at once, with no output from `discover` and a `cancelled` event from `send --json`. |
| The sender's CompleteAck deadline is not restarted by ignorable messages | No test: the in-memory receiver cannot send ignorable messages. The code restarts the deadline only when the number of acknowledged files grows, and ignorable messages are capped at 16 in a row. |
| exFAT / vfat placeholder fallback | Tested only with injected errors, not on a real exFAT or vfat volume. |
| MitM relay showing different SAS codes end to end (planned tests `channel::mitm_relay_sas_differs`, `security::mitm_relay_sas_codes_differ`) | Not implemented (planned). Covered at the protocol level by `mitm_split_handshakes_sas_independent`, and the pinned-trust case by `security::mitm_relay_rejected_by_pinned_trust`. |
| Pre-auth slots recover after silent connections (planned test `security::silent_preauth_slots_recover`) | Not implemented (planned). Admission limits are covered by `usecases::admission::tests::admission_limits_global_per_ip_and_session` and `usecases::admission::tests::one_session_per_fingerprint_regardless_of_session_slots`; the 10 s handshake deadline releases silent connections. |
| Performance regressions in CI | Not automated. Benchmarks run by hand with `scripts/bench/loopback.sh`. |
