# Real loopback handoff verification

This directory contains orchestration helpers only. They do not emulate a client, a
server or ViaProxy. The evidence comes from real Mojang server/client processes and
the built PlayerKernel plugin loaded by ViaProxy 3.5.1. GUI play (walking, chat,
inventory) is performed in the real client by the operator; it is not synthesized by
these scripts.

## What was verified

Clean run, 2027-01-01 20:16:34 local time, commit `f89bfb9`:

- Source A: real 1.20.1 server world, real 1.20.1 client connected through ViaProxy.
- Destination B: real 1.20.4 server, with the test player's three files absent before
  the handoff (`replacedExisting=false` for stats, advancements and player data).
- `pk handoff PKAlice 127.0.0.1:25702` staged, committed and reported
  `HANDOFF_SUCCEEDED` at 20:16:34.720.
- The same real client remained in the world. Opening the inventory showed 10 dirt,
  matching A. RCON on B reported `Count: 10b`, health 20, food 20, XP level 0 and the
  same position as A. After walking and sending chat on B, the authoritative count
  was still 10.
- B logged `[Not Secure] <PKAlice> round10-clean-migrated`; this is real serverbound
  chat arriving at the promoted destination.
- B rewrote its playerdata (800 bytes) and statistics (446 bytes); advancement bytes
  stayed at the migrated value. This shows the destination used and updated the
  staged vanilla state. Plugin-produced jar: 206246 bytes, SHA-256
  `50a815253bcd67f87c56d184f2048f95416ebc5d55b47733d9b6571ee9386e42`.

This is an offline loopback result. It does not establish online-mode, remote,
cross-world-terrain or other-player migration safety.

## Dirty destination warning

The earlier `f89bfb9` run reused a destination that still held files from a failed
attempt. It reported dirt count 10 on A and 20 on B. Repeating from an actually clean
destination with the same plugin jar and same client produced 10 on both sides and
kept 10 after play. The discrepancy was therefore associated with the dirty target,
not with the inventory type or slot mapping. The earlier run remains recorded as a
failed cleanliness check; do not cite it as a clean inventory-preservation result.

After a pre-attachment failure, the destination server may asynchronously save the
briefly logged-in player *after* PlayerKernel has restored/deleted the staged files.
The proxy cannot observe that server-side save completion. Before a retry, stop the
target and remove that player's `playerdata`, `stats` and `advancements` artifacts
(or restore them from a known-good backup). Never treat a failed attempt as proof
that the target is clean.

## Loopback layout

Use disposable offline-mode servers. A representative external layout:

```text
<root>/
  A1201/server.jar, server.properties, world/        # source
  B1201/server.jar, server.properties, world/        # destination, already has terrain
  client1201/args.txt, run.log                       # real client game dir
  client1201-classpath.txt                           # classpath used by client args.txt
  proxy/ViaProxy.jar, plugins/PlayerKernel-*.jar
  proxy/run.log, proxy/commands/                     # console log and trigger directory
```

Install the built adapter jar into `proxy/plugins/`. The snapshot properties are in
`README.md` at the repository root; the runner below supplies them explicitly. Player
identity is the offline UUID of `PKAlice` used by the disposable worlds.

## Steps

1. Back up both `server.properties`. For the test only, set `online-mode=false`,
   `enable-rcon=true`, distinct `rcon.port` values (`25775` source, `25776` target),
   a local-only password and `server-port` 25701/25702. RCON binds loopback. Do not
   reuse these settings on an exposed server.
2. Archive/remove the test player's three files on B while B is stopped. Start with
   `playerdata/<uuid>.dat`, `stats/<uuid>.json` and `advancements/<uuid>.json` absent.
3. Start A and B with real Java 17+ server jars. For the disposable B only, use RCON
   `difficulty peaceful` and `gamerule doMobSpawning false` so a hostile mob cannot
   kill the subject during the observation window.
4. Start the proxy from the repository root:

   ```powershell
   python scripts/real-loopback/proxy_runner.py `
     --java <java.exe> --proxy-dir <root>\proxy `
     --source-playerdata <root>\A1201\world\playerdata\<uuid>.dat `
     --target-playerdata-dir <root>\B1201\world\playerdata `
     --log <root>\proxy\run.log --pid-file <root>\proxy\pid.txt `
     --command-dir <root>\proxy\commands
   ```

5. Start the real old client against the proxy address (127.0.0.1:25801). If a
   quick-play startup attempt times out while loading resources, retry from the real
   client's Multiplayer -> Direct Connection screen. Confirm A lists PKAlice.
6. Read source state, then trigger from a separate shell:

   ```text
   python scripts/real-loopback/rcon.py 25775 "list"
   python scripts/real-loopback/rcon.py 25775 "data get entity PKAlice Inventory"
   Set-Content -NoNewline <root>\proxy\commands\handoff.txt "pk handoff PKAlice 127.0.0.1:25702"
   ```

   `rcon.py` reads `PK_RCON_PASSWORD` or defaults to the disposable local password
   `pk-e2e-local-only` used for these runs.
7. Require plugin events `PLAYER_PROGRESS_SNAPSHOT_STAGED` and
   `PLAYER_STATE_SNAPSHOT_STAGED` with `replacedExisting=false`, then corresponding
   `COMMITTED ... reason=target-attached` and `HANDOFF_SUCCEEDED`. Query B RCON:
   `list`, `data get entity PKAlice Inventory`, `Pos`, `Health`, `foodLevel`,
   `XpLevel`, `OnGround`, `active_effects`. Compare to A, not just the client HUD.
8. In the real client on B, open inventory (E), close it, hold W, then press T, type a
   unique message and press Enter. Re-query B RCON and check B's server log for the
   chat line, position change and updated stats/playerdata.
9. Stop only the disposable processes you started (RCON `stop` for servers, close the
   client, stop the runner). Restore `server.properties` from backup. Archive logs,
   RCON transcripts, screenshots, hashes and the commit SHA outside version control.

## Additional negative checks

- Unreachable destination / aborted preparation: use the same flow with no listener
  on the target port; require `HANDOFF_FAILED`, client still in A and restored files.
- Full/partial filesystem failures and option validation belong in deterministic unit
  tests; those tests must never be cited as a real handoff.
- After any deliberately failed target attempt, verify the dirty-target warning above
  before running a clean preservation check.

## Final reconciliation regression (2027-01-01)

- Validated implementation commit: `963dd978da48de63d46f495df8075e2fe738d37f`
  (`fix: reconcile late destination saves after rollback`). The later
  documentation update only records this result and changes no runtime code.
- The release-21-target adapter artifact
  `PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar` had SHA-256
  `d8340d3d89efca26fa331601d50d72bf2b975d0a508a57fb7b32f8aff0c0842f`
  and class-file major version 65. An earlier locally rebuilt artifact targeting
  Java 25 (major version 69) loaded but failed the live legacy handoff with the
  extra-byte bundle decoder error. Keep the adapter build on its Java 21 target.
- Real isolated 1.20.1 client, ViaProxy, primary A and peaceful 1.20.4
  destination B. B's active UUID `.dat`, stats JSON and advancements JSON were
  absent before the attempt (an old `.dat_old` backup was ignored).
- `HANDOFF_SUCCEEDED` was followed by all three
  `*_SNAPSHOT_COMMITTED ... reason=target-attached` events. More than 25 seconds
  later B still listed `PKAlice`, at the same position with 10 dirt, health 20,
  food 20, XP 0 and on-ground true. The destination's three files existed and
  matched the adapter's staged SHA-256 values.
- Holding W on the real client moved B's authoritative position from
  `(59.946, -60, 27.804)` to `(60.685, -60, 27.711)`. Chat
  `final-reconcile-verified-ok` appeared in B's server log as
  `[Not Secure] <PKAlice> ...`. No destination decoder error or plugin rollback
  occurred. The HUD stayed at 10 dirt with full health and hunger.
- Late-write reconciliation after rollback is covered by deterministic adapter
  unit tests, including late writes to newly created and previously existing
  files, committed-state protection and stale-attempt isolation. This run is a
  positive-path check, not a real-server late-save fault injection.
