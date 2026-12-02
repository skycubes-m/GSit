---
name: build-toolchains
description: Verify Java, Gradle, dependency, and server build identities.
---

# Build toolchains

Use when changing or verifying the wrapper, plugins, compiler settings, API bundles, dependencies, or server builds.

- Invoke the checked-in wrapper and record the actual JDK, compiler toolchain, bytecode target, task, and selected dependencies.
- Keep compiler JDK, emitted bytecode, compile API, configured server, and runtime-tested server as separate facts.
- Resolve snapshots and dynamic coordinates to exact artifacts; record source and checksums when provenance matters.
- Treat wrapper files, build scripts, version catalogs, dependency locks, and included modules as build inputs.
- Do not claim hermetic, bit-for-bit reproducible, offline, or fully pinned builds without checking every relevant input.
- Use a bounded disposable environment for approved toolchain experiments. Do not install host runtimes or alter build policy as incidental cleanup.
