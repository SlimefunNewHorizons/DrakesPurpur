# DrakesPurpur 26.2 - Performance, network and startup report

Scope: ver/26.2 engine, run on Nova (powerful) and Star VPS (8 cores, 6 GB, modest). Production stays on 1.21.11.
Symptoms investigated: high ping on the VPS test, slow startups. Facts below were checked against this repo
(`purpur-server/src/minecraft`, `paper-server`) and GitHub license metadata (2026-10-28). Not legal advice.

## 1. Findings in our own code (biggest wins)

| Finding | Effect | Status |
|---|---|---|
| `DrakesBackupManager` ran `7z a -mx=3 .` with all cores at normal priority, 1 h after boot, with stdout piped to nobody (buffer fills, 7z can block forever) | CPU/IO starvation of the tick and Netty threads on 8 cores = ping spikes; stuck backup process | Fixed (nice 19, ionice idle, `-mmt=2`, no pipe, timeout, deferral on high MSPT, fixed hour) |
| No in-engine measurement artifact for before/after tests | Cannot compare configs reproducibly | Added `drakes-data/perf-status.json` |
| No load response: view/simulation distance fixed under sustained overload | MSPT and outbound traffic stay high | Added load governor (**on** by default, see section 3) |
| `/drakes gc` calls `System.gc()` (stop-the-world on G1) | Tick stall if used on a live server | Documented; avoid during play |
| `RyzenWorkerPool` parallelism = cores-2 (6 threads on 8 cores) competes with main/Netty on the VPS | Contention | Same default; optional cap `workers.max-threads` (section 3). Keep usage off the tick path on the VPS |
| `settings.tps-catchup` defaults to true in Purpur | After a lag spike the server runs extra ticks back to back, amplifying jitter | Recommend `false` on VPS |

## 2. Candidate matrix

Engine license: Purpur is MIT, but the built engine incorporates Paper/Spigot (GPL-3.0, with LGPL/MIT parts), so the distributed
combination is effectively GPL-3.0. LGPL-3.0, MIT, Apache-2.0 code can be incorporated with attribution; GPL-3.0 patches
(Pufferfish, Folia, Canvas) are compatible with the combined work only with source availability (we publish) and headers kept.
Attribution goes in `NOTICE`. "In 26.2" was checked in the code unless marked (U = unverified).

| Candidate | License | Already in 26.2? | Applies to 26.2 | Expected gain | Risk | Decision |
|---|---|---|---|---|---|---|
| Lithium (CaffeineMC) | LGPL-3.0 | Partly (Moonrise/Paper cover chunk, entity lookups); the rest (block-entity, hopper, AI) not | Mod mixins, need manual port per system | MSPT medium | Medium-high (many small behaviour changes, Slimefun interplay) | Defer; port individual systems later with NOTICE |
| Starlight / ScalableLux | LGPL-3.0 / LGPL-3.0 | Starlight lighting already inside Moonrise (`StarLightInterface`) | Yes | Already realised | - | Rejected: duplicate |
| FerriteCore | MIT | No (client/server memory, blockstate dedupe) | Mixin port needed | RAM -10-40%, GC less | Medium (touches core registries) | Backlog; mostly memory |
| ModernFix | LGPL-3.0 | No | Mostly client/startup of modded; dynamic resources N/A | Startup of mod loaders only | - | Rejected: not applicable to Paper |
| Krypton (network) | LGPL-3.0 (U) | Yes: Netty `FlushConsolidationHandler` in `ServerConnectionListener` (`Paper.disableFlushConsolidate`), compression tuning exists | Yes | Already realised | - | Rejected: duplicate |
| VMP (Very Many Players) | MIT | Mostly (Moonrise per-player chunk send/tracking, `chunk-loading-basic`) | Partial | Small | Medium | Rejected: duplicate; tune config instead |
| C2ME | MIT (+ second license in monorepo) | Yes in effect (Moonrise async chunk IO/gen/worker threads) | Via `chunk-system.*` config | Chunk gen/load | Low | Config only |
| Pufferfish (DAB, async mob spawning, etc.) | GPL-3.0 | No: our `patches/unapplied-server` holds the old Pufferfish port, DAB absent | Needs NMS patch on current sources | MSPT high with many entities (DAB) | Medium-high (rebase, entity AI) | Backlog #1: rebase DAB as a patch, needs full patch build |
| Leaf | Inherits upstream (GPL-3.0) | No | Needs patch ports | Medium | Medium (async pathfinding/spawn are risky for Slimefun) | Rejected for now |
| Gale | Mixed (MIT build files, patches GPL-3/LGPL) | No | Patch ports | Small-medium | Medium | Cherry-pick ideas only |
| Petal | GPL-3.0, archived 2022 | No | Obsolete | - | High | Rejected: archived |
| Canvas | GPL-3.0 | No | Patch ports; tracks newer Paper | Medium | High (Folia-style regions) | Rejected |
| Folia | GPL-3.0 | No | Regionised threading breaks Bukkit plugins (Slimefun) | High on big hosts | Very high | Rejected |
| Paper recent patches / Mojira bug fixes | GPL-3.0/MIT | Come with the upstream rebase | Yes | Varies | Low | Keep rebasing on Paper; do not backport by hand |
| Network config: compression, `max-joins-per-tick`, packet limiter, native transport | n/a (config) | Yes (epoll only; no io_uring in 26.2 code) | Yes | Ping/join spikes | Low | Profiles below |
| Backup throttling / measurement / load governor | Original code | n/a | Yes | Ping spikes, MSPT | Low | Implemented |

Mojira "vanilla bug fixes": Paper carries the relevant ones upstream; hand-porting adds merge cost without measured gain.
io_uring: not present in `EventLoopGroupHolder` (epoll only); epoll is correct on Linux x86_64, no action.

## 3. Implemented (all switchable in `drakes-data/perf.yml`, created with safe defaults)

1. `perf.status`: JSON snapshot every 10 s (TPS, MSPT, ping avg/p50/p95/max, heap, GC time/count, load average, per-world distances/chunks/entities, governor step, backup flag). Read-only. Default on.
2. `backup.*`: backup under `nice -n 19` + `ionice -c3`, `-mmt=2`, stdout discarded, 180 min timeout, deferral while MSPT > 35 (up to 12 x 10 min), optional fixed hour (`start-hour`). Default on, same schedule as before unless `start-hour` is set.
3. `load-governor.*`: when MSPT > 45 for 30 s, lowers send-view and simulation distance one step (down to 6/3 with the shipped `perf.yml`; 6/4 if the file lacks the keys); restores one step after MSPT < 30 for 180 s. Hysteresis, every change logged. Default **on**.
   Optional, off: `heap-high-percent` (0 = MSPT only; e.g. 82 also steps down on heap use) and `min-view-distance` (0 = view distance untouched; e.g. 5 also lowers it to that floor).

The pieces below come from PR #5 and ship **disabled**. With the defaults, or with an older `perf.yml` that lacks these keys, the server
behaves as it did without them (`DrakesPerfOptInTest`). Section 6 has the measurements; turn them on only if they help your case.

| Key in `perf.yml` | Default | What it does when enabled |
|---|---|---|
| `chunk-reclaimer.enabled` | `false` | Every 10 s sets Paper's global player unload delay and drops the `World#loadChunk` tickets of worlds without players |
| `chunk-reclaimer.unload-delay-ticks` | `200` | Paper's own value (10 s). It overrides `chunks.delay-chunk-unloads-by`. Range 1-200; `<= 0` leaves it alone |
| `chunk-reclaimer.empty-world-idle-seconds` / `max-unloads-per-sweep` | `30` / `64` | Seconds without players before a sweep / cap per world and sweep. Force-loaded chunks and plugin chunk tickets are never touched |
| `memory-guard.enabled` | `false` | Above `trim-heap-percent` (`85.0`), at most once per `cooldown-seconds` (`60`), clears the LOD cache and forgets idle session state. No `System.gc()` |
| `native.hybrid.offheap-cache` | `false` | Keeps LOD tiles serialized and compressed (Rust, or Java without the library), capped at `lod-cache-max-mb` (`16`), instead of as heap objects |
| `workers.max-threads` | `0` | `RyzenWorkerPool`: `0` = `max(4, cores - 2)`, `-1` = conservative automatic, `> 0` = fixed cap |

Known limits, checked in the 26.2 sources:
- Paper already expires `World#loadChunk` tickets after `chunk-gc.period-in-ticks` (600 ticks), so sweeping empty worlds gained nothing (section 6).
- Nothing in the server fills `HorizonLodCache` today except its self-test, so `offheap-cache` saves nothing until something uses it.
- The session maps that `memory-guard` prunes are filled only by plugins and `/drakes test`.

All code is original (no third-party code copied); see `NOTICE` for the ideas credited.

## 4. Recommended profiles (documented, not applied)

### Star VPS (8 cores shared, 6 GB, one server)

JVM (Java 25; G1 stays the safe choice at <= 8 GB, ZGC generational only if pauses prove to be the cause):
```
-Xms5G -Xmx5G -XX:+AlwaysPreTouch -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:G1HeapRegionSize=8M
-XX:G1NewSizePercent=30 -XX:G1MaxNewSizePercent=40 -XX:G1ReservePercent=15 -XX:InitiatingHeapOccupancyPercent=20
-XX:+ParallelRefProcEnabled -XX:ParallelGCThreads=4 -XX:ConcGCThreads=2 -XX:+DisableExplicitGC
-XX:+PerfDisableSharedMem -XX:+UseStringDeduplication -Dio.netty.leakDetection.level=disabled -Dusing.aikars.flags=https://mcflags.emc.gs
```
(Leave ~1 GB for the OS/Netty off-heap; ParallelGCThreads=4 so GC does not take every core. Check the log for "Unrecognized/obsolete VM option" on the first boot.)
Faster starts: create an AOT cache once (`-XX:AOTCacheOutput=drakes.aot` on a training run, then `-XX:AOTCache=drakes.aot`, JEP 483/514), or on Java 21+ `-XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=drakes.jsa`; run from a local SSD, not NFS/rclone.

`server.properties`: `view-distance=7`, `simulation-distance=5`, `network-compression-threshold=256`, `use-native-transport=true`, `sync-chunk-writes=false`, `max-tick-time=-1`, `entity-broadcast-range-percentage=75`, `rate-limit=0` (packet limiter is in paper-global).

`config/paper-global.yml`:
```
chunk-system: {io-threads: 2, worker-threads: 3}
chunk-loading-basic: {player-max-chunk-send-rate: 40.0}
# max-joins-per-tick: 3 (find the key in the generated file; only change values, keep the rest)
packet-limiter: {all-packets: {interval: 7.0, max-packet-rate: 500.0, action: KICK}}
```
`config/paper-world-defaults.yml`: `entities.spawning.per-player-mob-spawns: true`, `chunks.delay-chunk-unloads-by: 10s`,
`chunks.max-auto-save-chunks-per-tick: 8`, `chunks.auto-save-interval: 6000`, `environment.optimize-explosions: true`,
`collisions.max-entity-collisions: 2`, `hopper.disable-move-event: true` (only if no plugin needs it; Slimefun cargo does not),
`misc.redstone-implementation: ALTERNATE_CURRENT`, `entities.spawning.despawn-ranges` soft 28 / hard 96 for monsters, `entities.behavior.nerf-pigmen-from-nether-portals: true`.

`spigot.yml`: `entity-activation-range: {animals: 16, monsters: 24, raiders: 48, misc: 8, water: 12, villagers: 16, flying-monsters: 32}`,
`tick-inactive-villagers: false`, `entity-tracking-range: {players: 48, animals: 32, monsters: 40, misc: 24, other: 48}`, `mob-spawn-range: 6`, `merge-radius: {item: 3.5, exp: 4.0}`, `nerf-spawner-mobs: true`.

`purpur.yml`: `settings.tps-catchup: false`, `settings.use-alternate-keepalive: true`, `settings.lagging-threshold: 19.0`.

`drakes-data/perf.yml`: `load-governor.enabled: true`, `backup.start-hour: 5`.

### Nova (powerful, several cores free)

Same files, with: heap `-Xms8G -Xmx8G` (more if RAM allows), `-XX:ParallelGCThreads=8 -XX:ConcGCThreads=3`; `view-distance=10`, `simulation-distance=7`;
`chunk-system: {io-threads: 3, worker-threads: 6}`, `player-max-chunk-send-rate: 75.0`; entity ranges at Paper defaults;
`load-governor.enabled: false`. ZGC option for A/B: `-XX:+UseZGC -XX:+ZGenerational -XX:SoftMaxHeapSize=7G` (drop all G1 flags; Java 25 already generational) - measure GC pause in `perf-status.json` (`gc_total_ms`).

Test order for the VPS: baseline -> `tps-catchup:false` + alt keepalive -> view/sim/ranges -> governor -> JVM flags. One change per run.

## 5. Measurement procedure

Script (read-only, kept outside this repository): `~/ai-hub/scripts/medir_rendimiento.sh <server_dir|host:dir> [segundos] [etiqueta]`.
1. Same world, same player count/bots, same plugin set; 2 min warm-up, 10 min sample.
2. Script samples `drakes-data/perf-status.json` every 10 s: median/p95 MSPT, min TPS, ping avg/p95, heap, GC ms delta, load average, backup running; plus host `ss -ti` RTT/retrans to the game port and CPU steal (`/proc/stat`).
3. Optional in-game: `/spark profiler start --timeout 600` then compare reports; `/tps`, `/mspt`, `/drakes saori status` (check `drakes-data/saori.yml` lag/ping rules).
4. Output: the script prints one summary line per run (TSV); paste lines in a table and compare by label.

## 6. Before/after benchmark of the optional pieces (PR #5)

Measured 2026-12-30 with `tools/perf-bench` on a real server built from each version.

- **Hardware:** Intel Core i5-10300H (4 cores / 8 threads), 20 GB RAM, Windows 11. A laptop with other programs open, not the VPS or Nova.
- **Java:** Temurin 25.0.4.1+1, `-Xms1536M -Xmx1536M -XX:+UseG1GC`. The same Rust library for every variant.
- **Repetitions:** 5 server starts per column, variants in rotating order, each on a fresh copy of the same world.
- **Load:** 4 in-memory `ServerPlayer`s flying at 24 blocks/s for 30 s over pregenerated terrain (seed 12345, view 8, simulation 5, peaceful).
  Before that, 400 `World#loadChunk` calls in a world without players.
- **Variants:** *production* = `7f4069e12`; *off* = this branch with the defaults; *on* = this branch with `chunk-reclaimer` (`unload-delay-ticks: 40`),
  `memory-guard` and `offheap-cache` enabled.

Median [min-max], n=5:

| Metric | Production | Off (default) | On |
|---|---|---|---|
| Loaded chunks in flight (mean) | 3133 [3120-3149] | 3111 [3060-3148] | **2135 [2118-2140]** |
| Heap retained after GC, MB | 664 [661-666] | 663 [656-668] | **569 [566-572]** |
| Heap used in flight (mean), MB | 1043 [1000-1103] | 1031 [999-1045] | 1051 [1018-1051] |
| GC time in flight, ms | 491 [478-537] | 523 [518-570] | 509 [497-533] |
| MSPT mean | 25.2 [22.1-28.9] | 23.4 [20.1-30.3] | 20.7 [19.0-21.6] |
| MSPT p95 | 47.1 [45.0-51.5] | 43.3 [40.3-56.6] | 41.3 [36.6-44.5] |
| Seconds until an empty world unloads | 30.7 [30.5-30.9] | 30.5 [30.4-30.7] | 30.6 [30.5-31.2] |
| `DrakesProfiler.takeSnapshot()`, us | 981 [791-1275] | **337 [305-680]** | 453 [260-509] |

What this shows:
- **Off matches production** in chunks, heap, GC and MSPT: the ranges overlap. Only the profiler snapshot is faster (about 3x), with the same figures.
- **On keeps 32% fewer chunks loaded and 14% less heap retained** (95 MB of 664). That comes from the shorter unload delay: the LOD cache was empty and
  `memory-guard` fired in 3 of the 5 runs and freed 0 session records and 0 tickets.
- **No proven MSPT or GC gain.** *On* has the lowest MSPT median, but its range overlaps with *off*, which is the same build.
- **Sweeping empty worlds gained nothing:** Paper unloads them at 30 s on its own.
- The cost of the shorter delay was not measured: a player who turns back within 2-10 s makes the server load those chunks again.
  Paper's `chunks.delay-chunk-unloads-by: 2s` sets the same value without the reclaimer.

LOD tile stores, 2048 tiles of real terrain (50.5 KB serialized each), 5 starts, 16 MB cap. Nothing in the server fills this cache today, so this is
potential, not a current saving:

| Store | Tiles kept | JVM heap, MB | Put, us (median) | Get, us (median) |
|---|---|---|---|---|
| Heap objects (default) | 2048 | 457 [443-460] | 1.6 [1.2-3.7] | 0.5 [0.4-1.0] |
| Compressed, Java | 1230 | 16.5 [15.5-17.2] | 1479 [1253-1678] | 245 [213-338] |
| Compressed, Rust off-heap | 1230 | ~0, plus 16.0 native | 1383 [1219-1431] | 217 [208-264] |

Compression saves about 94% of the memory per tile and makes each access hundreds of times slower. Rust and Java take similar time; Rust only moves
the 16 MB out of the heap.

**Not measured:** real network and clients (the players have no socket), plugins such as Slimefun, Linux, the VPS, runs longer than a minute,
`workers.max-threads`, `load-governor.heap-high-percent` and `min-view-distance`.

To repeat it (needs Java 25 and accepting the [Minecraft EULA](https://aka.ms/MinecraftEULA); about 30 minutes; every start uses a new directory):
```
EULA=true JAVA=/path/to/jdk-25/bin/java tools/perf-bench/run.sh build/perf-bench/run <production.jar> <branch.jar> <rust_library_dir> 5
```

## 7. Structure searches off the main thread (`async-locator`)

On by default. Applies to `/locate structure` typed by a player and to exploration maps.

- `StructuresLocateEvent` fires on the main thread; only the search runs on the pool.
- A map keeps its request in its custom data (`drakes_map_search`) and gets its target while a player carries it, also after a restart.
- A villager shows the map as out of stock until it has a target. If nothing is in range, the trade is removed the next time it is opened and is not replaced.
- Functions, command blocks, `execute store` and the console search in place, as in Paper, and can stall the server.
- Maps are searched off the main thread only when `treasure-maps.find-already-discovered` is `true` for them (Dallas: both). Otherwise the search marks the structure as explored, could not be repeated, and runs in place.
- A search that fails is retried only after a restart.
- `async-locator.enabled: false` restores the Paper behaviour. Maps still pending are completed anyway.

## 8. Experimental cache safety follow-up

Keep `native.hybrid.offheap-cache`, `memory-guard`, `chunk-reclaimer` and `entity-guard` off.
Native cached data is now stored in boxed slices rather than vectors retaining raw-sized allocations;
native `get` returns an independent copy even after growing its reusable scratch buffer; a rejected
encoded LOD tile invalidates the older tile at the same key. Isolated tests cover these cases, including
real native FFM and the Java fallback. These changes do not make the cache production-ready: transient
native failures, backend transitions, concurrency and long-running memory behavior still need review and
staging. The cache is not populated by normal server activity today.

Entity guard remains unsafe to enable without further work: disabling the top-level `perf` switch stops
its restore task, and mobs frozen by the old version lack a recoverable marker. See the play-test plan
in `docs/STRUCTURE_LOCATOR_PLAYTEST.md`; it has not been performed with a real client.
