---
name: folia-region-safety
description: Keep Paper and Folia API access on the owning entity, region, global, or async context.
---

# Folia region safety

- Check the current API contract for the exact target build before changing scheduling or world/entity behavior.
- Use an entity scheduler for work that follows an entity across regions; handle retired and rejected tasks.
- Use a region scheduler for location-owned state. Use the global scheduler only for global-owned state.
- Move blocking I/O and pure computation off server threads, then schedule Bukkit/Paper access back to its owner.
- Check ownership before reading each entity in a passenger or vehicle tree. A safe root does not make its children safe to inspect.
- Shared collections do not make mutable server objects safe for cross-region access. Exchange immutable snapshots and define stale-state handling.
- Do not wait on another region task, future, or teleport from a region/entity thread. Any test-only rendezvous must be narrowly scoped and strictly bounded.
- Treat retirement, cancellation, disable, and removal as normal lifecycle outcomes. Clean up references and tasks accordingly.
- Compile, enable, and exercise the exact Paper and Folia artifacts independently; these prove different levels of compatibility.
