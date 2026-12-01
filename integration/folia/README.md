# Paper and Folia integration harness

This opt-in harness builds the current GSit jar, installs it with a small probe plugin, and runs disposable Paper and Folia 26.3 servers in Docker. It uses offline-mode protocol clients on loopback only. It does not connect to public or production servers.

## Pinned inputs

`versions.json` records the PaperMC v3 metadata URL, stable build, artifact URL, source revision, and SHA-256 for each server. The Folia target is 26.3 build 28 at `b5c780830a3987889675871592c76668f37d88cb`; its Paper parent is `545bf48adfe4bc4984d7e43986e91bdf0d5ba556`. The same-version Paper comparison is stable build 273, the latest 26.3 build present when these pins were checked. These are exact builds from different dates, so the comparison checks the same Minecraft release line rather than claiming identical server source.

The server runtime uses the immutable multi-architecture Eclipse Temurin 25 JRE image digest in `versions.json`. The protocol client and 26.3 data are test-only Git dependencies pinned to commits that contain 26.3 packet support; the harness does not add them to the production plugin. Those commits were still under review upstream when checked. The client runs without Microsoft authentication and uses no account credentials. The client dependency closure does not yet have a committed npm lockfile. The two direct Git sources are pinned, but npm transitive package versions may resolve differently over time; commit a generated lockfile before treating client setup as byte-for-byte reproducible. The data source contains all supported game versions, so client setup can consume substantial disk.

## Run

Requirements: Docker with about 2 GiB available to the server container, Node.js 24+, npm, JDK 25, and enough free disk for the Gradle build, protocol client data, server downloads, and temporary world data. The test-only client setup can consume substantial disk because its upstream data source contains all supported game versions.

Build only, with no EULA file or server process:

```sh
./integration/folia/run.sh --build-only
```

Run the integration suite after explicitly accepting Minecraft's EULA for disposable local test servers:

```sh
./integration/folia/run.sh --accept-eula --platform both
```

The EULA flag is required before the runner downloads or starts a server. It writes `eula=true` only inside a newly created temporary directory, which the runner removes on exit. Without the flag the runner stops before creating a server directory. The test servers use random localhost ports, a temporary world, a generated RCON password, `online-mode=false`, and a two-thread Folia region configuration. Docker containers and temporary files are cleaned up on normal exit and handled signals.

Use `--platform paper` or `--platform folia` to run a single server. The runner polls bounded readiness and scenario conditions; timeouts fail the run rather than retrying a failed assertion. The script prints a JSON summary and diagnostic server output before cleanup.

## Assertions in A.0

- Both jars must match their pinned SHA-256 before Docker starts.
- GSit and the probe plugin must enable, and two independent offline protocol clients must join.
- On Folia, two players are moved to distant chunks. The probe schedules work through each player's entity scheduler, records `isOwnedByCurrentRegion`, and uses a bounded barrier to prove the callbacks ran at the same time on distinct tick threads. The test does not infer region independence from coordinates alone.
- Both players start and stop `/sit` concurrently. The probe checks the public GSit events and inspects each real player's vehicle/passenger tree from its owning entity scheduler.
- The clients smoke `/crawl` and `/lay` start/stop events.
- The probe starts PlayerSit through GSit's service API using two real player sessions in the same region, checks the passenger chain, then exercises dismount, teleport, quit, and death cleanup. This covers the service lifecycle; the player-click gesture itself is not part of A.0.
- GSit reload runs while both players are seated at distant coordinates. On Folia they are first proven to occupy independently ticking regions; on Paper they share the server tick thread. The harness checks cleanup events, passenger state, and that both client sessions remain connected.

The probe reads entity and player state only in entity-scheduler callbacks. Event records use GSit's public API events; log scanning is diagnostic only and never determines pass/fail.

## Diagnostics and limits

Per-client game keepalive RTT samples from `Player#getPing()`, passenger/entity trees and counts, TPS output where available, and server log warnings are collected as diagnostics. Ping values are not pass/fail thresholds. If the server exposes no sample, the report marks that diagnostic unavailable. The harness does not claim per-region MSPT when the selected server command does not expose it.

Two-player elytra carry and separate loaded-chunk versus new-chunk cases are deferred from A.0. No baseline defect is marked expected-failure: an unmet assertion fails the run, and the runner does not classify a failure as a product bug without runtime evidence.

There is no default pull-request workflow for this server suite. Running it costs server startup time and requires explicit EULA opt-in; the runner uses temporary data and has no publishing step. Server inputs, JVM image, and direct client commits are pinned; the npm transitive dependency lockfile remains an open reproducibility item.
