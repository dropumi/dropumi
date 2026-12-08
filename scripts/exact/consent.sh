#!/usr/bin/env bash
# SPDX-License-Identifier: MPL-2.0
#
# ADR-0017 gate E2 on a real device: the Exact app's consent prompt with the
# real core. Each case sends one unverified offer from the dropumi CLI on this
# Mac (which confirms its side of the code), drives the app with Exact's agent
# (`agent <host> --live`: the wall clock; on the Mac it never takes the focus),
# then checks what the CLI saw. Android: the CLI reaches the phone through
# `adb forward`, and the phone must be unlocked with the app allowed to run.
# iOS: the CLI reaches the phone over Wi-Fi, at the address the app reports
# (read through the agent, never printed); the phone (DROPUMI_TEST_PHONE,
# default "iPhone 15") must be unlocked, with Developer Mode, UI Automation
# and Local Network for Dropumi allowed, on the same Wi-Fi as this Mac.
#   escape  the platform's Back on the dialog (Escape on the Mac, Back on Android) declines
#   return  Return never accepts (on the Mac it does nothing; on Android it
#           presses the focused button, Decline, the dialog's first)
#   accept  Accept, pressed after arming, delivers the file
#   expire  an unanswered prompt ends with the core's 120 s timeout
# The prompt's logic (arming, Return, expiry, closing) is also checked on
# Exact's runner by apps/exact/app.test.contract.
#
# Usage: bash scripts/exact/consent.sh mac|android|ios [case …]   (default: escape return accept expire)
# Needs: a release CLI (cargo build --release -p dropumi-cli), Bun 1.4.2 on PATH,
# DEVELOPMENT_TEAM for signing. Uses throwaway CLI identities (mktemp -d).
set -uo pipefail

platform="${1:-}"; shift || true
case "${platform}" in
  mac) host=(macos) ;;
  android) host=(android) ;;
  ios) host=(ios --device --phone "${DROPUMI_TEST_PHONE:-iPhone 15}") ;;
  *) echo "usage: $0 mac|android|ios [case …]" >&2; exit 2 ;;
esac
target=127.0.0.1
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
drop="${root}/target/release/dropumi"
[[ -x "${drop}" ]] || { echo "error: build the CLI first: cargo build --release -p dropumi-cli" >&2; exit 2; }
EXACT="$(bash "${root}/scripts/exact/setup.sh")"
export EXACT EXACT_FEEDBACK=0
work="$(mktemp -d)"
# DROPUMI_CONSENT_KEEP=1 keeps the CLI and agent logs (their folder is printed).
trap '[[ -n "${DROPUMI_CONSENT_KEEP:-}" ]] && echo "logs: ${work}" >&2 || rm -rf "${work}"' EXIT
mkdir -p "${work}/cli" "${work}/files"
echo "Dropumi consent test" > "${work}/files/e2.txt"
port=47321

# One offer: once the new app listens, send, confirm the code, wait for the answer.
offer() {
  local log="$1" fifo="${work}/ctl.$RANDOM"
  mkfifo "${fifo}"
  "${drop}" --config-dir "${work}/cli" send "${work}/files/e2.txt" --to "${target}:${port}" \
    --allow-unverified --json --control-stdin < "${fifo}" > "${log}" 2>&1 &
  exec 3>"${fifo}"
  for _ in $(seq 1 100); do grep -q '"event":"sas"' "${log}" && break; sleep 0.1; done
  echo '{"cmd":"confirm"}' >&3
  wait $!
  exec 3>&-
}

# Whether the app under test listens now (a copy started after `started` on the Mac).
listening() {
  if [[ "${platform}" == ios ]]; then
    nc -z -G 1 "${target}" "${port}" >/dev/null 2>&1
  elif [[ "${platform}" == android ]]; then
    local found
    local hex
    hex="$(printf '%04X' "${port}")"
    # /proc/net/tcp*: local address "<ip>:<port in hex>", state 0A is LISTEN.
    found="$(adb shell "cat /proc/net/tcp6 /proc/net/tcp" 2>/dev/null \
      | awk -v h="${hex}" '{ n = split($2, a, ":"); if (a[n] == h && $4 == "0A") print }')"
    [[ -n "${found}" ]]
  else
    local pid
    pid=$(lsof -t -nP -iTCP:${port} -sTCP:LISTEN 2>/dev/null | head -1)
    [[ -n "${pid}" ]] && (( $(date -j -f "%a %b %d %T %Y" "$(ps -o lstart= -p "${pid}" | xargs)" +%s) >= started ))
  fi
}

stop_app() {
  if [[ "${platform}" == ios ]]; then
    started=0
    return # the agent ends its drive by closing the app
  elif [[ "${platform}" == android ]]; then
    adb shell am force-stop io.github.dropumi.exact
  else
    pkill -f "io.github.dropumi.exact/macos/Dropumi.app" 2>/dev/null
  fi
  started=0
  while listening; do sleep 0.5; done
}

run_case() {
  local name="$1" want="$2"; shift 2
  local log="${work}/${name}.cli"
  stop_app
  started=$(date +%s)
  ( for _ in $(seq 1 600); do listening && break; sleep 0.5; done
    sleep 8; offer "${log}" ) &
  local helper=$!
  bun "${root}/scripts/exact/run.mjs" "${root}/apps/exact" agent "${host[@]}" --live "$@" > "${work}/${name}.agent" 2>&1
  local agent=$?
  sleep 2; kill "${helper}" 2>/dev/null; wait "${helper}" 2>/dev/null
  local seen
  seen="$(grep -o '"event":"[a-z_]*"\|"reason":"[a-z_]*"' "${log}" 2>/dev/null | sed 's/"[a-z]*":"\([a-z_]*\)"/\1/' | tr '\n' ' ')"
  local pass=false
  if [[ "${want}" == "!"* ]]; then
    # "!word": the offer reached the app, and the CLI never saw `word`.
    [[ " ${seen}" == *" offer_sent"* && " ${seen} " != *" ${want#!} "* ]] && pass=true
  else
    [[ " ${seen}" == *" ${want}"* ]] && pass=true
  fi
  if [[ ${agent} -eq 0 && ${pass} == true ]]; then
    echo "ok   ${name}: ${seen}"
  else
    echo "FAIL ${name} (agent exit ${agent}; wanted ${want}): ${seen}"
    grep -E "^op [0-9]+/" "${work}/${name}.agent" | head -3
    failed=1
  fi
}

failed=0
started=0
if [[ "${platform}" == android ]]; then
  if [[ "$(adb shell dumpsys window 2>/dev/null | grep -c 'isKeyguardShowing=true')" != 0 ]]; then
    echo "error: the Android phone is locked; unlock it and keep the screen on" >&2
    exit 1
  fi
  adb forward "tcp:${port}" "tcp:${port}" >/dev/null
  trap 'adb forward --remove "tcp:${port}" >/dev/null 2>&1; [[ -n "${DROPUMI_CONSENT_KEEP:-}" ]] && echo "logs: ${work}" >&2 || rm -rf "${work}"' EXIT
fi
if [[ "${platform}" == ios ]]; then
  # The phone's Wi-Fi address, from the app itself (kept out of the output).
  bun "${root}/scripts/exact/run.mjs" "${root}/apps/exact" agent "${host[@]}" --live "perf frames live 10000" "tree" \
    > "${work}/address.agent" 2>&1
  target="$(grep -o '\[receive.address\] "Address [0-9.]*"' "${work}/address.agent" | head -1 | grep -o '[0-9][0-9.]*[0-9]')"
  [[ -n "${target}" ]] || { echo "error: the app reported no Wi-Fi address (is the phone on Wi-Fi and unlocked?)" >&2; exit 1; }
fi
cases=("$@"); [[ ${#cases[@]} -eq 0 ]] && cases=(escape return accept expire)
wait30=("perf frames live 30000")
# Let the core open before the first press (the screen says "Opening the core" until it has).
ready=("perf frames live 4000")
for c in "${cases[@]}"; do
  case "${c}" in
    escape) run_case escape "rejected declined" "${ready[@]}" "tap receive.everyone" "perf frames live 14000" "back" "perf frames live 2000" ;;
    return) run_case return "!accepted" "${ready[@]}" "tap receive.everyone" "perf frames live 14000" \
              "type prompt.title key Enter" "perf frames live 4000" "state" ;;
    accept) run_case accept "accepted" "${ready[@]}" "tap receive.everyone" "perf frames live 14000" "tap prompt.accept" "perf frames live 4000" ;;
    expire) run_case expire "rejected timeout" "${ready[@]}" "tap receive.everyone" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" ;;
    look) run_case look "offer_sent" "${ready[@]}" "tap receive.everyone" "perf frames live 25000" "state" "tree" "screenshot ${work}/look.png window" ;;
    *) echo "unknown case: ${c}" >&2; failed=1 ;;
  esac
done
stop_app
exit "${failed}"
