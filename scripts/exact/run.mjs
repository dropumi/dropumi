// SPDX-License-Identifier: MPL-2.0
//
// Runs an Exact command for apps/exact (ADR-0017). It does what the exact.mjs
// file that `exact new` writes does, without the machine paths that file
// embeds: EXACT names the checkout that scripts/exact/setup.sh prepared.
// Usage: EXACT=<checkout> bun scripts/exact/run.mjs <app dir> <exact verb> [args…]
import { resolve } from 'node:path';

const EXACT = process.env.EXACT;
const [dir, ...args] = process.argv.slice(2);
if (!EXACT || !dir) {
  console.error('usage: EXACT=<checkout> bun scripts/exact/run.mjs <app dir> <verb> [args…]');
  process.exit(2);
}
const app = resolve(dir);
process.env.EXACT_FEEDBACK = '0';
const { preservePaths } = await import(resolve(EXACT, 'scripts/paths.mjs'));
process.env.EXACT_CHECKOUT_SPELLING = EXACT;
preservePaths(app, EXACT);
const { ensureBun } = await import(resolve(EXACT, 'scripts/bun.mjs'));
ensureBun('1.4.2');
const { run } = await import(resolve(EXACT, 'scripts/app-cli.mjs'));
process.exit(await run({ dir: app, name: 'dropumi', exact2: EXACT, args }));
