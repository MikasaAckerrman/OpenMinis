# Native `minisd` grep/glob — P-51

Status: 23.12.2026 — **code-only / host-static** change to the native daemon
search engine (`src/native/minisd/src/engine/files.rs`). No device was touched
(G2), no APK was built (G3), and no UI/browser/iOS file was changed. Device
numbers and real-workspace sizes remain `[НП]`.

## 1. What changed

- **Direct `memchr = "2.8"` dependency** in
  [`src/native/minisd/Cargo.toml`](../src/native/minisd/Cargo.toml). The locked
  version stays **2.8.3** (already transitive in
  `src/native/minisd/Cargo.lock`; the lockfile diff is one dependency line
  under the `minisd` package). License: **Unlicense OR MIT**
  ([`config/licenses/inventory.json`](../config/licenses/inventory.json),
  [`THIRD_PARTY_LICENSES.md`](../THIRD_PARTY_LICENSES.md)). No regex crate and
  no other new dependency were added.
- **`grep_sync` case-sensitive path:** `memmem::Finder` on the literal needle
  replaces `str::contains`; the result contract is byte-for-byte identical
  (literal substring, UTF-8 safe).
- **Binary NUL probe:** `memchr(0, &bytes[..min(len, 8192)])` replaces the
  slice `.contains(&0)` scan; the probe window (first 8 KiB) is unchanged.
- **`grep_sync` `ignore_case` path:** the per-line `line.to_lowercase()`
  allocation is gone for ASCII lines. The needle is lowercased once
  (`needle.to_lowercase()`), then:
  - an ASCII line with an ASCII-folded needle is searched in place with
    `memchr`/`memchr2` on the first byte plus `eq_ignore_ascii_case` for the
    rest (no allocation);
  - an ASCII line with a non-ASCII folded needle is rejected without work
    (ASCII lowercasing cannot produce non-ASCII);
  - a line containing non-ASCII characters falls back to the exact
    `line.to_lowercase().contains(&needle_lower)` expression, preserving the
    full Unicode lowercase contract (`İ` -> `i` + combining dot, final sigma,
    Kelvin sign, `ß` not `ss`, etc.).
- **`glob_sync`:** a pattern without `*`/`?` is detected once with
  `memchr2(b'*', b'?', pattern)` and matched by exact byte equality instead of
  recursive backtracking; wildcard patterns keep the original recursive
  matcher. Relative/basename target strings use `Cow<str>` instead of an
  allocation per file.

## 2. Contract tests

Added to `engine::files::tests` (same file, normal `cargo test`):

| Test | Pins |
|---|---|
| `grep_ignore_case_keeps_unicode_lowercase_contract` | Kelvin sign, U+0130, Greek final sigma, `ß` vs `STRASSE`/`STRAẞE` |
| `grep_ignore_case_matches_mixed_ascii_and_non_ascii_lines` | ASCII fast path + non-ASCII fallback together |
| `grep_case_sensitive_finds_multibyte_substrings` | memmem on UTF-8 bytes, no false matches |
| `grep_nul_probe_covers_exactly_first_8k_bytes` | NUL at byte 8191 skipped, NUL at byte 8192 scanned |
| `glob_literal_fast_path_matches_reference_semantics` | parity oracle: pre-P-51 recursive matcher vs new matcher over 11 patterns × 11 names |
| `glob_literal_path_pattern_matches_exactly` | literal path glob through the tool API |

The ignored test `bench_grep_and_glob_fixture` is the reproducible benchmark
described below.

## 3. Benchmark fixture and results

Fixture (generated deterministically by `bench_grep_and_glob_fixture`, cleaned
up afterwards): **240 files** (16 directories × 15 files, `.rs`/`.txt`),
**9,112,417 bytes**, 360 lines per file; every 12th line is non-ASCII Cyrillic
(8.3% of lines), and the last file holds one rare `ZebraUnicorn` /
`уникальный` match so each `grep` scans the whole tree before matching once.
`glob_recursive_rs` uses `**/*.rs` (180 matches); `glob_literal_path` uses
`src/d15/f14.rs` (1 match).

Command (host `Linux 7.2.9-2-cachyos x86_64`, `rustc 1.99.1`, release profile):

```bash
cd src/native/minisd
cargo test --release --offline -- --ignored --nocapture bench_grep_and_glob_fixture
```

Nine measured samples per scenario after two warm-up runs; times in ms
(`[ИЗМ]`, host x86_64 only):

| Scenario | Before min / median / p90 / p95 / max | After min / median / p90 / p95 / max | Median Δ |
|---|---:|---:|---:|
| `grep_case_sensitive` | 7.077 / 7.124 / 7.228 / 7.228 / 7.228 | 6.839 / 6.895 / 7.134 / 7.134 / 7.134 | **−3.21%** |
| `grep_ignore_case_ascii` | 15.798 / 15.890 / 16.054 / 16.054 / 16.054 | 13.219 / 13.325 / 13.538 / 13.538 / 13.538 | **−16.14%** |
| `grep_ignore_case_unicode` | 15.884 / 15.951 / 16.092 / 16.092 / 16.092 | 11.657 / 11.841 / 11.999 / 11.999 / 11.999 | **−25.77%** |
| `glob_recursive_rs` | 0.213 / 0.214 / 0.221 / 0.221 / 0.221 | 0.199 / 0.201 / 0.206 / 0.206 / 0.206 | **−6.07%** |
| `glob_literal_path` | 0.184 / 0.185 / 0.189 / 0.189 / 0.189 | 0.168 / 0.170 / 0.171 / 0.171 / 0.171 | **−8.11%** |

Both runs used the same fixture builder and match-count assertions (`matches`,
`files_matched`, `files_scanned`, `truncated` identical). Raw logs:

- before: `/tmp/p51-bench-before.log` (SHA-256
  `0428e920ab8889202bfcfcb3e38b2a1a978c7d352c68a00ddedbf922185e6a2c`),
  commit `cc777528` (test/benchmark commit; implementation still pre-P-51);
- after: `/tmp/p51-bench-after.log` (SHA-256
  `ae0cd88f452ed9631b04cf476966471ced7fe919a064a8c424c12b7c4d3aedcb`),
  commit `91be12c7` (P-51 implementation).

## 4. Not measured / `[НП]`

- Device / arm64 numbers and real workspace sizes — `[НП]` until G2.
- APK size/compression impact — `[НП]` until G3 (the crate was already in
  `Cargo.lock` as a transitive dependency, so no new package is downloaded).
- Any claim about on-device speedup or battery/RAM: none is made here; only
  the host benchmark above is `[ИЗМ]`.
