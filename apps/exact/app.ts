// SPDX-License-Identifier: MPL-2.0
import type { Answer, Result, Sources } from './app.contract.d.ts';

// The native module owns the core (Rust, through dropumi-ffi): sockets, files and Noise.
export const grants = 'device.local-network purpose.localNetwork';

const unavailable = { ok: false, error: 'Dropumi runs only in the apps.' };

// Without the native module (Exact's web host and its build checks): no core, no prompt.
const idle: Result<'coreState'> = {
  platform: '', address: '', ready: false, receiving: false, port: 0, everyoneUntil: 0,
  promptId: '', promptKind: '', peer: '', claims: '', trusted: false, code: '',
  files: 0, bytes: 0, firstFile: '', expiresAt: 0,
};

const sources: Sources = {
  deviceIdentity: async (_args, _store, _storage, native) =>
    native?.available
      ? (await native.later({ op: 'identity' })) as Result<'deviceIdentity'>
      : { name: '', fingerprint: '' },
  coreState: async (_args, _store, _storage, native) => {
    if (!native?.available) return idle;
    native.watch('core');
    return native.call({ op: 'state' }) as Result<'coreState'>;
  },
  startReceiving: async (_args, _store, _storage, native) =>
    native?.available ? (await native.later({ op: 'start' })) as Result<'startReceiving'> : unavailable,
  letEveryoneSend: async (_args, _store, _storage, native) =>
    native?.available ? (await native.later({ op: 'everyone' })) as Result<'letEveryoneSend'> : unavailable,
  // Only ever called from a press (the Contract's accept, decline and cancel actions).
  answer: async ([id, kind, yes], _store, _storage, native) =>
    native?.available ? (await native.later({ op: 'answer', id, kind, yes })) as Result<'answer'> : unavailable,
};
export const answer: Answer = (source, args, store, storage, native) => sources[source](args, store, storage, native);
