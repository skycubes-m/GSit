# Paper and Folia integration harness

This opt-in A.0 harness builds GSit and a test-only probe plugin, then runs disposable Paper and Folia 26.3 servers in Docker. Offline protocol clients connect only through published loopback ports. No production server or configuration is used.

## Pinned inputs and provenance

`versions.json` records PaperMC v3 metadata URLs, stable build numbers, official artifact URLs, SHA-256 checksums, and source commits. Folia is build 28 (`b5c780830a3987889675871592c76668f37d88cb`), published at `2026-11-24T20:01:05Z`. Its v3 metadata also lists commit `545bf48adfe4bc4984d7e43986e91bdf0d5ba556` with message “Update Paper”; this is stored as `metadataPaperCommit`. The Folia source at the pinned release separately sets `paperRef=827eeeb9077c4cc7231eaacb7ffcf597d4fedd9f`, stored as `sourcePaperRef`. The metadata commit and the source dependency are different provenance values.

The matching Paper baseline is stable build 273 (`f9a9898347343ac23a52f51fa1ac31180b560177`), published at `2026-12-01T09:41:35Z`. These builds target the same Minecraft release line but do not claim identical server source. The artifact SHA-256 values come from the corresponding official v3 metadata responses and are checked again after download.

Docker uses the immutable Eclipse Temurin 25 JRE image digest recorded in `versions.json`. The protocol client is installed from its exact public 26.3 compatibility commit and uses Minecraft protocol 777. The npm package code for `minecraft-data` is pinned to 3.109.0; because that package release does not include 26.3 data, the runner fetches the exact data-only commit listed in `versions.json`, verifies its SHA, and runs the package's data generator. The linked upstream compatibility changes were still open when these pins were checked. RCON uses the exact `rcon-client` 5.0.0 release; its published compatibility table lists fragmented-reply tests on Minecraft 26.3 and Paper 26.3. This harness additionally exercises it on the pinned Folia build. The lockfile pins the full npm dependency closure and client archive checksums; the runner copies it into the temporary client directory before running `npm ci`. The data source includes many Minecraft versions and uses additional disk space.

## Run

Requirements: Docker, Node.js 24+, npm, JDK 25, and enough free disk for the focused Gradle build, client dependencies, server downloads, and temporary worlds.

The GSit artifact is a focused test fixture: the build includes `core` and `v26_3`, matching this pinned server line. It is not a release distribution and does not compile or validate the other version modules. Both Gradle invocations write to `integration/folia/build/focused-26.3/`; they do not overwrite the standard release or probe build outputs. The build-only report prints SHA-256 values for both generated JARs and writes an artifact manifest with the exact Git revision, source-input fingerprint, artifact kind, and JAR hashes.

Build both test artifacts without accepting the EULA, downloading a server, or creating server data:

```sh
./integration/folia/run.sh --build-only
```

Run both disposable servers after explicitly accepting Minecraft's EULA for these local tests:

```sh
./integration/folia/run.sh --accept-eula --platform both
```

The active-session reload regression scenario is separate because a runtime run on the pinned Folia baseline reproduced a region ownership exception in `SitService.handleSafeSeatDismount` while the plugin unloaded seats across regions. Run that repro explicitly. The known baseline regression is classified only when a new `GSitReloadEvent`, no new `GSitLoadedEvent`, the unexpected command result, and a matching ownership exception in log lines appended since the pre-command boundary are all observed. Missing or uncorrelated evidence is blocked; harness/client failures and other blocked scenarios also exit nonzero:

```sh
./integration/folia/run.sh --accept-eula --reuse-artifacts --platform folia --include-reload-repro
```

When both locally built JARs and their manifest already exist, `--reuse-artifacts` skips Gradle only after validating the exact `HEAD`, relevant tracked/dirty/untracked build and runtime inputs, fixture kind, filenames, and both SHA-256 values. Generated build and dependency-output directories are excluded from the input fingerprint. A stale, changed, tampered, or incomplete artifact set is rejected:

The fingerprint covers the root `src/main/` source set, the complete root `resources/` tree, the focused modules, the probe's complete `src/` tree, and the relevant Gradle and harness inputs. The build snapshots `HEAD` and the input fingerprint before either Gradle invocation and checks them again after both builds, during manifest creation, and before writing the manifest. If the revision or inputs change, it rejects the build without publishing a manifest.

```sh
./integration/folia/run.sh --accept-eula --reuse-artifacts --platform both
```

This mode supports running the Docker integration on a host that has Docker and Node.js but no JDK 25. It does not download or change the test JARs; their SHA-256 values are included in each platform's report. Artifacts copied from another host are accepted only if the matching source revision and inputs are present and all manifest checks pass; the manifest is integrity evidence, not a signature or independent attestation.

The runner requires the explicit `--accept-eula` flag before server setup. It writes `eula=true` only inside a fresh temporary server directory, uses a temporary world and generated RCON password, sets Bukkit's same-IP connection throttle to `-1` in the disposable `bukkit.yml` so both local clients can join, and sets peaceful difficulty with natural mob spawning disabled for deterministic fixtures. It removes server files and containers during cleanup. The empty flat world has a surface at Y=-60; scenario resets return players to that observed ground level. Each server receives a random host port published on loopback. Folia uses two region threads. Use `--platform paper` or `--platform folia` for one server.

## Assertions

- The selected server artifact is downloaded from its pinned official URL and its SHA-256 is checked before startup. GSit and the probe plugin must enable.
- The scheduler contract scenario invokes GSit's `TaskService` with real player and location objects, then compares its entity, location, and global ownership checks with independent server checks. On Folia, the players are placed in distant regions so global and async callbacks must reject ownership of both entities and their owner-captured location snapshots, while each player region rejects the other player's entity and location. On Paper, the same checks use its shared server-thread ownership semantics. Owner tick observations independently verify deferred execution, minimum delay, and repeating cadence without wall-clock timing: Folia uses the player's region-owned tick age, and Paper uses the internal server tick counter. The scenario also verifies immediate rejection of a retired entity, the mutually exclusive entity run/retirement outcome, registry cleanup after retirement and self-removal, actual cancellation, null/double cancellation, and deterministic registration, cancellation, and retirement race transitions. Isolated legacy classpath fixtures verify brand-less Folia marker detection and Paper/Bukkit negative outcomes; the Folia runtime also calls `removeEntity` from the global region and checks completion on the entity owner. A final disposable-server check confirms disabled one-shot and repeating submissions return `DISABLED` or `null` without callbacks.
- On Paper, a separate scenario temporarily selects `TaskService`'s legacy Bukkit fallback and exercises its entity, location, global, async, delayed, and repeating routes, including retirement cleanup after the deferred legacy validity check. Folia skips that scenario because it requires native region schedulers. This tests the fallback implementation on Paper 26.3; it does not claim to run against an API artifact that lacks the modern scheduler classes.
- Two real offline 26.3 protocol sessions join. The pinned protocol library sends exactly one keepalive response with the request ID; the client library's normal timeout remains enabled. The harness resolves relative teleport flags, sends the complete 26.3 `teleport_confirm` fields and `player_loaded`, and sends a grounded movement packet that the server observes.
- On Folia, two players are moved to distant chunks. The probe checks entity ownership, then uses a one-second test-only barrier to prove their callbacks overlap on different region threads. Coordinates alone do not count as proof.
- Two real players run GSit's `/sit` start and stop concurrently. The probe captures each helper UUID at creation, checks ownership before reading passenger state, and independently confirms helper removal in the still-loaded chunk after `EntityRemoveEvent`. A one-second rendezvous at GSit's `PreEntitySitEvent` aligns entry into the actual seat-creation path; a second bounded rendezvous measures post-event callback overlap. The combined interval proves concurrent operation lifetimes on distinct owned region threads, but does not directly observe overlap of the internal collection writes. A remaining helper is reported with its UUID and state; an unload, missing removal event, or cross-region lookup is blocked rather than treated as removal.
- The sit lifecycle assertions check the entity and block indexes after both concurrent creates and removals, mutate detached API snapshots to confirm those mutations do not affect service state, reject a duplicate create without dismounting or replacing the existing seat, and verify `sitCount` increments once per create and remains cumulative after removal. A same-owner `PreEntityStopSitEvent` callback attempts and fails a duplicate create while the old seat is still indexed; a real `EntityStopSitEvent` listener then creates a replacement after old indexes and helper cleanup submission, and an owner-scheduled observation after the original removal returns checks that the replacement indexes and passenger link remain. `getAllSeats()` keeps its public `HashMap<UUID, Seat>` return descriptor and returns a detached snapshot.
- Twenty real `/sit` start/stop cycles produce an event response larger than 4096 bytes, verifying the RCON client's multi-packet response framing with live GSit records.
- Real client commands smoke Crawl and Pose start/stop events.
- The probe uses GSit's service API with two real sessions in the same region to start PlayerSit, checks the passenger chain, then exercises dismount, teleport, quit/reconnect, and death/respawn.
- The opt-in `--include-reload-repro` scenario reloads GSit while both sessions are seated at distant coordinates. It snapshots probe events and timestamped Docker logs before the command, then requires a new `GSitReloadEvent`, no new `GSitLoadedEvent`, an unexpected command result, and the matching ownership exception in the appended log segment to classify the known regression. The failure evidence includes the live session list at that point.

The pinned Minecraft RCON client handles TCP framing and multi-packet responses; output over one megabyte is rejected. It polls readiness and scenario state with deadlines. If a scenario fails, it attempts to restore the fixture and continues; if recovery fails, later scenarios are marked blocked. Paper and Folia runs are independent. Each scenario is reported as passed, skipped, blocked, a product-regression repro with runtime evidence, or a harness/client failure. There are no blanket expected failures; diagnostic logs never determine pass/fail outside the explicit reload repro's correlated runtime evidence.

## TaskService ownership and migration

The explicit scheduling methods always defer their work. Entity, location, global, and async routes are distinct; global ownership does not confer ownership of an entity or location on Folia. `owns(Entity)` and `owns(Location)` query the current owner on APIs with region support and use the main-thread check on legacy Bukkit. `ownsGlobal()` checks the global tick thread (or legacy main thread). `isAsyncContext()` reports only callbacks submitted through this service's async route and does not authorize Bukkit world, chunk, or entity access.

Seat removal reserves its owner UUID through the cancellable pre-stop event and the old seat's dismount/helper cleanup. It commits old-seat timing statistics and conditionally releases that reservation before the public stop event, so same-owner integrations can create a replacement from the completed stop callback. The `finally` path removes only its own reservation token and cannot clear a later removal's reservation.

Modern scheduler API availability and Folia runtime identity are separate checks. Paper and Folia both expose the native scheduler API, while the probe compares the runtime identity with Paper's `ServerBuildInfo` Folia brand check. GSit resolves that modern brand API reflectively and, only when `ServerBuildInfo` is absent, checks for the legacy `RegionizedServerInitEvent` marker. It does not infer Folia from global-thread methods shared with Paper, and modern Paper's brand result remains authoritative even though current Paper APIs also expose the marker type.

For entity one-shot scheduling, `ACCEPTED` means the selected scheduler accepted the request. On native entity schedulers, an immediate `null` is reported as `REJECTED` and runs neither callback; retirement after acceptance invokes the supplied retirement callback once instead of the run callback. That callback is restricted to cleanup that does not inspect or mutate Bukkit world, chunk, or entity state. Legacy Bukkit cannot report retirement at submission time, so it queues a main-thread validity check. Disabled services return `DISABLED`. Repeating tasks are removed from the registry on cancellation, runtime failure, scheduling rejection, and native entity retirement. A repeating callback that removes its own entity is treated as cancellation and does not invoke the retirement callback; the legacy fallback invokes it if a later tick observes an invalid entity before running. Platform terminal states are reconciled on the next `getTasks()` or cancellation access. `getTasks()` returns a detached, weakly consistent snapshot.

The migrated callsites make their existing context explicit: network checks use async scheduling, delayed entity packet updates use their target entity, global event delay work uses the global scheduler, and the global Pose updater retains its global scheduler. The older boolean/nullable overloads remain for callers whose routing differs by API generation. In particular, `false` plus an entity or location selects its owner on newer APIs but the async Bukkit scheduler on legacy APIs. Unscoped Crawl callbacks capture a player and multiple helper entities, so they remain on the compatibility adapter until their shared ownership is verified. These callbacks need a separate ownership decision before migration; this change does not redirect their reads or writes.

## Diagnostics and limits

Per-client `Player#getPing()` samples are reported as game keepalive RTT estimates without a pass/fail threshold. Player locations, ownership, on-ground/gliding state, entity counts and passenger trees, TPS output where available, and server warnings are diagnostics. Per-region MSPT is reported unavailable when the selected server exposes no stable sample.

Elytra carry comparisons against solo and independent gliders, and separate loaded-chunk versus new-chunk cases, remain outside this baseline because the pinned headless client does not model client-side elytra physics or chunk streaming. The observed reload defect is an opt-in product-regression repro, not an expected pass/fail exception in the default suite. The harness adds no default PR workflow; server startup requires the EULA opt-in and takes longer than a normal build.
