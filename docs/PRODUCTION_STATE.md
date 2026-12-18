# DrakesPurpur: what runs in production (verified 2026-12-18)

Purpose: avoid confusion between the branches of this repository. This file describes the state on the day it was written; update it on every production jar change.

## Production artifact (Dallas)
- File: `/server.jar` on the Dallas Pterodactyl server (Paperclip bundle), 101,395,697 bytes, uploaded 2026-11-30 23:59 UTC.
- SHA-256: `b37ac0f79dfe0289cdb09a35a00dfd6cdadc08597d19710f3ab7d081b9e32ac4`
- Inner server jar: `META-INF/versions/26.2/purpur-26.2.jar`, manifest `Implementation-Version: 26.2-DEV-961db49`, vendor date `2026-11-26 14:28:40 -0300`. The server reports `Purpur version 26.2-DEV-feat/slimefun-native-engine@961db49`.
- Branch line: **`feat/slimefun-native-engine`** (the monolith with the Slimefun native/hybrid engine). It is NOT `ver/26.2` (modular) and NOT the experimental or Rust-mods branches.

## Which commit is it, exactly?
- The version string says `961db49` (2026-11-26), but that commit does not contain the datapack pacing work. The jar does contain it (`DrakesDatapackPacing`, `DrakesSelectorIndex`, `DrakesTagSet` found inside), so it was built from `961db49` plus the perf change that was committed afterwards.
- That perf change is PR #2, merged into this branch as `49ecf67` / merge `7f4069e12` on 2026-11-30 (same day as the upload). **Treat `origin/feat/slimefun-native-engine` at `7f4069e12` as the production source.**
- Not verified: a byte-for-byte rebuild of that commit was not done, so there could be local differences we cannot see. When the next jar is built, record its commit and SHA-256 here.
- The jar contains the hybrid bridge from PR #1 (`HybridAdmin`, `HorizonLodCache`). It does NOT contain the off-heap cache, the chunk reclaimer, the multi-engine launcher, the mod compatibility analyzer or the Rust mod loader.

## Branch map
| Branch | Purpose | In production? |
|---|---|---|
| `feat/slimefun-native-engine` | Monolith with the Slimefun native engine | YES (this is what runs) |
| `ver/26.2` | Modular line | No |
| `experimental/horizon-rust-hybrid-engine` | Hybrid Rust engine + mods experiments (PR #1, #4 merged here) | No |
| `drakes-rust-mods` | Rust mod loader work; PR #5 (open) comes from here, base `experimental/...` | No |

Divergence on 2026-12-18: production has 34 commits that `experimental/...` lacks, and `experimental/...` has 12 that production lacks.

## Open work
- PR #5 (Rust off-heap chunk cache, resource optimizations, multi-engine launcher): on hold. CI fails in `applyPaperServerFilePatches`; base is not the production branch. See the review comment on the PR.
- Proposal under discussion: a separate repository for mod-capable servers, kept apart from Slimefun and from this production line.

## Rules
- Do not change the production jar from the experimental branches. Only a reviewed PR against `feat/slimefun-native-engine`, tested on staging (TPS, CPU, memory vs the current jar), may produce the next production jar.
