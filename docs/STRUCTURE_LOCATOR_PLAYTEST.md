# Structure locator: real-player test plan

Status: **not performed**. Use an isolated staging server with build 148 (`c1e529164`), the same
plugins and `perf.yml` as Dallas, test worlds and a consenting tester. Do not buy trades, create,
modify or move inventory items on Dallas under the current read-only restriction. Do not restart
Dallas. Use disposable staging worlds and accounts only.

Beforehand record the jar hash, build, UTC time, dimension, player position, player count, TPS and
MSPT. Confirm the tester has permission for `/minecraft:locate` on staging; permissions on Dallas may
differ. Keep screenshots and server log excerpts without private data. Allow enough time for the
search; a pending map or trade is not a failure by itself.

1. **Player command:** in a known staging world use `/minecraft:locate structure minecraft:stronghold`.
   Expect a result with coordinates for a structure known to exist; travel in creative mode and
   confirm it. Record the response time and MSPT. Repeat for a known datapack structure, e.g.
   `yggdrasil:asgard`, only where that datapack and structure are present. If absent, mark not applicable.
2. **Exploration map:** obtain a disposable loot exploration map in staging. Carry it until the
   search completes, open it and verify that it has a target marker. Follow it far enough to confirm
   the target matches the named structure. Record elapsed time and logs; never use a player's real map.
3. **Cartographer:** use a disposable villager and supplies. Before a search completes, the map offer
   should show out of stock; after completion it should be purchasable and point to a real structure.
   Record trade status before/after and verify the destination. If no offer appears, distinguish villager
   level/random trades from a locator failure and repeat with a controlled fixture.
4. **Unavailable target:** in an isolated controlled world with no matching structure in range, verify
   no bogus target is returned. A cartographer offer is removed after an unsuccessful search and is not
   replaced. Failed searches retry only after a restart; do not restart Dallas for this test.
5. **Pending map across restart:** only in staging, keep a disposable map pending, stop and restart the
   test server, rejoin with it and verify the target resolves. Record times and errors; a completed map
   does not test the pending path.
6. **Plugin event:** on staging, a test plugin cancels `StructuresLocateEvent` in one case and supplies
   a target in another. Verify cancellation/result and that event callbacks run on the main thread.

Check logs for `StructuresLocateEvent`, asynchronous event exceptions, map search failures, watchdog
warnings and long ticks. Compare with a quiet baseline, but do not claim a performance improvement from
one sample. Console, functions, command blocks and `execute store` use synchronous searches and may
stall the main thread; test these only separately in an isolated environment. Results must specify pass,
fail or not applicable for each case; simulated-player tests are not a substitute for a real client.
