---
name: test-architecture
description: Select tests that prove independent behavior at the boundary a change can break.
---

# Test architecture

- For each assertion, identify the contract and a plausible regression that makes it fail.
- Derive expected results from user-visible behavior, a protocol/API contract, or an independent fixture; do not mirror the implementation as the oracle.
- Exercise the strongest relevant owner boundary. Add another layer only for a distinct risk such as wiring, persistence, scheduler ownership, or protocol ordering.
- Mocks and synthetic fixtures prove only their own contracts. Keep them distinct from real server and client evidence.
- Control asynchronous order with bounded synchronization or deterministic scheduling, not arbitrary sleeps or retries.
- Preserve lifecycle, cancellation, stale-state, failure, and recovery cases when they are part of the contract.
- Pin the server, Java runtime, plugin artifacts, and client identity for claims about a specific Paper/Folia runtime.
