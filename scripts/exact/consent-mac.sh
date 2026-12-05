#!/usr/bin/env bash
# SPDX-License-Identifier: MPL-2.0
#
# ADR-0017 gate E2 on the real Mac: the Exact app's consent prompt with the
# real core. Each case sends one unverified offer from the dropumi CLI (which
# confirms its side of the code), drives the app with Exact's agent
# (`agent macos --live`: the wall clock, never taking the focus), then checks
# what the CLI saw.
#   escape  Escape (the platform's Back on a dialog) declines
#   return  Return does not accept (the case then declines with Escape)
#   accept  Accept, pressed after arming, delivers the file
#   expire  an unanswered prompt ends with the core's 120 s timeout
# The prompt's logic (arming, Return, expiry, closing) is also checked on
# Exact's runner by apps/exact/app.test.contract.
#
# Usage: bash scripts/exact/consent-mac.sh [case …]   (default: escape return accept expire)
# Needs: a release CLI (cargo build --release -p dropumi-cli), Bun 1.4.2 on PATH,
# DEVELOPMENT_TEAM for signing. Uses throwaway CLI identities (mktemp -d).
set -uo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
drop="${root}/target/release/dropumi"
[[ -x "${drop}" ]] || { echo "error: build the CLI first: cargo build --release -p dropumi-cli" >&2; exit 2; }
EXACT="$(bash "${root}/scripts/exact/setup.sh")"
export EXACT EXACT_FEEDBACK=0
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
mkdir -p "${work}/cli" "${work}/files"
echo "Dropumi consent test" > "${work}/files/e2.txt"
port=47321

# One offer: once the new app listens, send, confirm the code, wait for the answer.
offer() {
  local log="$1" fifo="${work}/ctl.$RANDOM"
  mkfifo "${fifo}"
  "${drop}" --config-dir "${work}/cli" send "${work}/files/e2.txt" --to "127.0.0.1:${port}" \
    --allow-unverified --json --control-stdin < "${fifo}" > "${log}" 2>&1 &
  exec 3>"${fifo}"
  for _ in $(seq 1 100); do grep -q '"event":"sas"' "${log}" && break; sleep 0.1; done
  echo '{"cmd":"confirm"}' >&3
  wait $!
  exec 3>&-
}

run_case() {
  local name="$1" want="$2"; shift 2
  local log="${work}/${name}.cli" started
  pkill -f "io.github.dropumi.exact/macos/Dropumi.app" 2>/dev/null
  while lsof -nP -iTCP:${port} -sTCP:LISTEN >/dev/null 2>&1; do sleep 0.5; done
  started=$(date +%s)
  ( for _ in $(seq 1 600); do
      pid=$(lsof -t -nP -iTCP:${port} -sTCP:LISTEN 2>/dev/null | head -1)
      if [[ -n "${pid}" ]] && (( $(date -j -f "%a %b %d %T %Y" "$(ps -o lstart= -p "${pid}" | xargs)" +%s) >= started )); then break; fi
      sleep 0.5
    done
    sleep 4; offer "${log}" ) &
  local helper=$!
  bun "${root}/scripts/exact/run.mjs" "${root}/apps/exact" agent macos --live "$@" > "${work}/${name}.agent" 2>&1
  local agent=$?
  sleep 2; kill "${helper}" 2>/dev/null; wait "${helper}" 2>/dev/null
  local seen
  seen="$(grep -o '"event":"[a-z_]*"\|"reason":"[a-z_]*"' "${log}" 2>/dev/null | sed 's/"[a-z]*":"\([a-z_]*\)"/\1/' | tr '\n' ' ')"
  if [[ ${agent} -eq 0 && " ${seen}" == *" ${want}"* ]]; then
    echo "ok   ${name}: ${seen}"
  else
    echo "FAIL ${name} (agent exit ${agent}; wanted ${want}): ${seen}"
    grep -E "^op [0-9]+/" "${work}/${name}.agent" | head -3
    failed=1
  fi
}

failed=0
cases=("$@"); [[ ${#cases[@]} -eq 0 ]] && cases=(escape return accept expire)
wait30=("perf frames live 30000")
for c in "${cases[@]}"; do
  case "${c}" in
    escape) run_case escape "rejected declined" "tap receive.everyone" "perf frames live 14000" "back" "perf frames live 2000" ;;
    return) run_case return "rejected declined" "tap receive.everyone" "perf frames live 14000" \
              "type prompt.title key Enter" "perf frames live 3000" "back" "perf frames live 2000" ;;
    accept) run_case accept "accepted" "tap receive.everyone" "perf frames live 14000" "tap prompt.accept" "perf frames live 4000" ;;
    expire) run_case expire "rejected timeout" "tap receive.everyone" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" "${wait30[@]}" ;;
    *) echo "unknown case: ${c}" >&2; failed=1 ;;
  esac
done
pkill -f "io.github.dropumi.exact/macos/Dropumi.app" 2>/dev/null
exit "${failed}"
