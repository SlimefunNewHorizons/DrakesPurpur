# DrakesPurpur: what runs in production

Purpose: avoid confusion between the branches of this repository. Update this file on every production jar change.
Last checked: 2027-01-02.

## Production artifact (Dallas)
- File: `/server.jar`, 106,703,783 bytes, deployed 2026-12-31.
- SHA-256: `82ee115e6fc31315bec88fb11dd9db3d99432fa0735317dcca352e0b1cd90489` (downloaded and hashed on 2027-01-02).
- The server reports `Purpur version 26.2-148-integration/chagui-7-8@c1e5291 (2026-12-31T11:04:22Z)`.
- Source: commit `c1e529164`, branch **`feat/async-structure-locator`**. `integration/chagui-7-8` was a temporary branch name and no longer exists.
- Build: workflow `monolito.yml` with `build_number=148` and `bundle=0`, `purpur-bundler` artifact. **Always use `bundle=0` for Dallas:** the bundled variant embeds the plugin suites, which can overwrite the ones in `plugins/`.

## What it contains on top of `feat/slimefun-native-engine`
`c1e529164` independently integrates the PR #7 and PR #8 heads and adds the asynchronous structure locator and its fixes. The default branch merge commits are **not** ancestors of `c1e529164`; the integration used separate merge commits.
**Those locator commits are not merged into `feat/slimefun-native-engine`.** A jar built from that branch would not have them.

## Switches
- The entity guard is off (the live `drakes-data/perf.yml` has no `entity-guard` section, and off is the default).
- The off-heap LOD cache, chunk reclaimer and memory guard from PR #8 are off (not set in `perf.yml`; default off).
- Not in the jar: the multi-engine launcher, mod compatibility analyzer and Rust mod loader of PR #5.

## Verification status
- Verified: jar hash and size, version string in the server log.
- Verified on 2026-12-31: boot in about 100 s, 20 TPS and 4.8 ms per tick with no players.
- Not verified: a byte-for-byte rebuild; `/locate`, exploration maps and cartographer trades with a real player; load with many players.

## Branch map
| Branch | Purpose | In production? |
|---|---|---|
| `feat/async-structure-locator` | Production line: native engine + PR #7, #8 + structure locator | YES (`c1e529164`) |
| `feat/slimefun-native-engine` | Default branch: monolith with the Slimefun native engine | PR #7 and #8 changes integrated separately |
| `ver/26.2` | Modular line | No |
| `experimental/horizon-rust-hybrid-engine` | Hybrid Rust engine and mod experiments | No |
| `drakes-rust-mods` | Rust mod loader and launcher; PR #5 (open) | No |

## Rollback
Previous jar: SHA-256 starting `61ad29a3`, kept by the operator. Rolling back also turns the old entity guard on by default:
add `entity-guard: {enabled: false}` to `perf.yml`.

## History
- 2026-11-30 to 2026-12: jar `b37ac0f7...` (101,395,697 bytes), `26.2-DEV-961db49` plus the datapack pacing change of PR #2.

## Rules
- Do not change the production jar from the experimental branches. Only reviewed changes, tested on staging
  (TPS, CPU and memory against the current jar), may produce the next production jar.
