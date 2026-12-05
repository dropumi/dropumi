// SPDX-License-Identifier: MPL-2.0
import type { Answer, Result, Sources } from './app.contract.d.ts';

// The native module owns the core (Rust, through dropumi-ffi); no other grant yet.
export const grants = '';

const sources: Sources = {
  deviceIdentity: async (_args, _store, _storage, native) =>
    native?.available
      ? (await native.later({ op: 'identity' })) as Result<'deviceIdentity'>
      : { name: '', fingerprint: '' },
};
export const answer: Answer = (source, args, store, storage, native) => sources[source](args, store, storage, native);
