#!/usr/bin/env bash
# SPDX-License-Identifier: MPL-2.0
#
# Gets the pinned Expo Exact checkout ready for building the apps (ADR-0017):
# fetches exactly the commit in exact.lock into a cache outside the repository,
# applies scripts/exact/patches/ in order, installs Exact's toolchain packages
# from its own lockfile, and checks the Bun version. Prints the
# checkout's path. Safe to run again: a ready checkout is reused.
#
# Usage: bash scripts/exact/setup.sh
# Environment: DROPUMI_EXACT_DIR overrides the checkout's folder (default under
# ~/Library/Caches/dropumi); EXACT_FEEDBACK=0 is set for every Exact command.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
lock="${here}/exact.lock"
value() { sed -n "s/^$1=//p" "${lock}"; }
repo="$(value repository)"
commit="$(value commit)"
want_bun="$(value bun)"
[[ "${commit}" =~ ^[0-9a-f]{40}$ ]] || { echo "error: exact.lock has no 40-hex commit" >&2; exit 1; }

dir="${DROPUMI_EXACT_DIR:-${HOME}/Library/Caches/dropumi/exact-${commit:0:12}}"
export EXACT_FEEDBACK=0

if ! command -v bun >/dev/null 2>&1; then
  echo "error: Bun ${want_bun} is needed (https://bun.sh); it is not on PATH" >&2
  exit 1
fi
have_bun="$(bun --version)"
[[ "${have_bun}" == "${want_bun}" ]] || echo "warning: Bun ${have_bun} found; Exact at this commit was tried with ${want_bun}" >&2

# The patches' and this script's checksums: a change to either re-creates the checkout.
patch_sum="$(cat "${here}"/patches/*.patch "${BASH_SOURCE[0]}" | shasum -a 256 | cut -c1-16)"
marker="${dir}/.dropumi-ready"
if [[ -f "${marker}" && "$(cat "${marker}")" == "${commit} ${patch_sum}" ]]; then
  echo "${dir}"
  exit 0
fi

rm -rf "${dir}"
mkdir -p "${dir}"
git -C "${dir}" init -q
git -C "${dir}" remote add origin "${repo}"
git -C "${dir}" fetch -q --depth 1 origin "${commit}"
git -C "${dir}" checkout -q --detach FETCH_HEAD
[[ "$(git -C "${dir}" rev-parse HEAD)" == "${commit}" ]] || { echo "error: fetched commit differs" >&2; exit 1; }
for patch in "${here}"/patches/*.patch; do
  git -C "${dir}" apply --whitespace=nowarn "${patch}"
  echo "applied $(basename "${patch}")" >&2
done
# Exact's own toolchain packages, from its lockfile only.
(cd "${dir}" && bun install --frozen-lockfile >&2)
printf '%s %s\n' "${commit}" "${patch_sum}" > "${marker}"
echo "${dir}"
