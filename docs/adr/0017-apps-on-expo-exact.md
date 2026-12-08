# ADR-0017: Apps on Expo Exact

- **Status:** Proposed. The apps move only after the Phase 0 gates below pass on real devices. ADR-0012 (Apple apps)
  and ADR-0013 (Android app) stay in effect until the native apps are retired; that later change supersedes them.
- **Date:** 2026-12-04
- **Related:** ADR-0001, ADR-0009, ADR-0012, ADR-0013, ADR-0016, [`../testing.md`](../testing.md),
  [`../../scripts/exact/`](../../scripts/exact/)

## Context

- The apps are native today: SwiftUI on iPhone, iPad and Mac (ADR-0012), Kotlin and Compose on Android (ADR-0013),
  over the Rust core through `dropumi-ffi` (ADR-0009).
- The maintainer decided on 2026-12-04 to move the apps' UI to [Expo Exact](https://github.com/expo/exact) on every
  platform. One UI layer instead of two is the goal.
- A spike outside the repository (2026-11-28 to 12-01) ran Dropumi on Exact:
  - the Mac ran the whole flow;
  - the app ran on an iPhone 15 and a Galaxy A54;
  - a three-device scenario passed 44 of 44.
- **What Exact offers at commit `72ce6332`** (MIT licence, 650 Industries / Expo):
  - one UI language for iOS, iPadOS, macOS and Android (and Linux);
  - the Mac menu bar (`-exact-menu="status"`), and a window-less app (`host.macos.window.keepRunning`);
  - notifications on all three platforms, document pickers, drag and drop, iPad split view;
  - keyboard shortcuts as Mac menu items, the Local Network grant, and Android `ACTION_SEND`.
- **What it does not offer.** Exact cannot listen on TCP or advertise on DNS-SD: an app has only `net.fetch`,
  `net.websocket` and DNS-SD browse. It also has no supported way to link an app's prebuilt native library.
- **Stability.** Exact is pre-1.0, "changes daily", and has no releases.

## Decision

1. **The UI moves to Exact; the core does not.** The Rust core, `dropumi-ffi` and the platform discovery adapters keep
   running as native code, inside Exact's one native module per platform (Swift on Apple, Kotlin on Android). That
   includes TCP, Noise, files and Bonjour/NSD. The module reuses the repo's `DropumiCore`/`DropumiAppState` (Swift) and
   `core`/`appstate` (Kotlin) from the same sources; it does not copy them. The protocol and the security rules do not
   change.
2. **Exact is pinned.** `scripts/exact/exact.lock` names one commit and the Bun version (1.4.2).
   - `scripts/exact/setup.sh` fetches exactly that commit into a cache outside the repository, then applies
     `scripts/exact/patches/` in order.
   - Each patch says why it exists, and each is offered upstream. A patch is dropped when upstream takes it.
   - Upstream pull requests are opened only after the maintainer reviews each one.
3. **Privacy is checked, not assumed.**
   - Every Exact command runs with `EXACT_FEEDBACK=0`. Exact's "feedback diary" upload is off.
   - Over-the-air updates stay off: `deploy.store` stays `"0"`.
   - The app's grants list only the LAN features it uses.
   - Gate E5 measures that nothing else leaves the device.
4. **Gates before the port.** Phase 0 proves each risk on real devices, with no simulator or emulator. A failed gate
   goes back to the maintainer before the port continues.

| Gate | What must hold |
|---|---|
| E1 Core packaging | The core loads in the Exact app on Mac, iPhone, iPad and Galaxy, built from the pinned commit with only the checked-in patches |
| E2 Consent and code screens | The arming delay; Escape (Mac) and Back (Android) decline; focus starts on the prompt; the Android overlay defence (threat model R23) stays |
| E3 Screen readers | TalkBack (Galaxy) and VoiceOver (iPhone, Mac) can read and operate Nearby, Send, the offer prompt, Codes match and Pair a device, including scrolled content. Exact's README says TalkBack support is incomplete |
| E4 Share | iOS: Exact's own share extension (an App Group inbox) reaches a send. Android: `ACTION_SEND` reaches a send |
| E5 Privacy | No traffic beyond the LAN peer and mDNS |
| E6 Background | iOS: `BGContinuedProcessingTask` from the native module. Android: the background-receiving plan (milestone 2c-2) without an app-defined foreground service, which Exact does not offer |
| E7 Android minimum | Exact needs API 29 (Android 10); the native app supports API 26. The maintainer decides |

5. **Then the port, in phases:**
   - Mac and Android to parity with the native apps;
   - then iPhone and iPad;
   - then tests: a Debug-only fake-core mode in the native modules for UI state tests, and the interop agents moved
     into the Exact app;
   - then a separate change that retires the native apps and supersedes ADR-0012 and ADR-0013.
   - The native pull requests stay maintained until then.
6. **Evidence labels.** A result names the Exact commit and says "Exact app". It never stands for the native app, or
   the other way round.

## Consequences

- One UI codebase in `apps/exact/`, instead of SwiftUI and Compose.
- A new build dependency: Exact and Bun 1.4.2, pinned. The Exact checkout is outside the repository and fetched by
  `setup.sh`, and `docs/dependencies.md` records it.
- **Regressions are possible:** TalkBack, Android 8 and 9, background transfers, and a custom iOS share extension.
  Gates E3, E4, E6 and E7 decide them explicitly, before any user sees an Exact build.
- Pre-1.0 churn: moving the pin is a deliberate change, re-run against the gates.

## Alternatives considered

- **Stay native:** offered to the maintainer on 2026-12-04 and not chosen.
- **Decide on Exact after a written proposal:** offered on 2026-12-04 and not chosen. The gates keep the risk
  checkable.
