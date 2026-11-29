# soulseek-rs protocol library

Source: https://github.com/michel/soulseek-rs
Revision: 434dcc0155ed87203cafcd1cf7b1a1073f88a63d
License: MIT; see LICENSE.

Only the protocol crate is vendored. Original source/test files and README are retained; Cargo.upstream.toml preserves the workspace manifest. Cargo.toml makes the crate standalone and pins libc.

Evanna uses this in an opt-in debug-only feasibility build, not a production feature. No shared directories are configured. Library defaults must not be treated as a completed phone resource/security assessment.

Local source changes:

- `utils/zlib.rs` reduces inflated search data to 8 MiB and peer listings to 16 MiB.
- `utils/logger.rs` suppresses logging on Android to keep peer and account details out of logs.
- `client/connection.rs` widens the platform's open-file limit for the comparison, fixing the 32-bit build.
- `message/message_reader.rs`, `message/mod.rs` and `types.rs` bound Android frames and search reply fields and use safe length arithmetic.
- `client/context.rs` retains only expected, timely browse replies on Android.
- `client/operations/transfers.rs` validates each offer against the queued file and rejects conflicting transfer tokens.
- `peer/download_peer.rs` locks the partial file before reading its offset so a reconnect cannot race a winding-down writer.

- Suppress eviction of newly admitted peers during a burst of unsolicited server-brokered connections. The Android QA bridge reports aggregate search counters without peer addresses or credentials.

Source delivery includes this directory and the bridge and build script.
