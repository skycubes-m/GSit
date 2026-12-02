---
name: addressing-feedback
description: Resolve review findings and test failures against current source and evidence.
---

# Addressing feedback

Use this when responding to review feedback, a regression report, or a repeated failure.

- Re-read the authorized scope, acceptance criteria, current source, exact diff, and revision under review.
- Classify each point as a verified defect, missing proof, stale guidance, material risk, optional preference, or out-of-scope request.
- Trace related findings to their shared owner or invariant before adding local workarounds.
- Treat a finding as evidence, not permission to change product behavior, compatibility promises, security boundaries, or publication policy.
- Preserve valid assertions. Do not suppress a deterministic product failure or relabel it environmental without evidence.
- Re-run checks affected by the repair and state which exact revision they cover.
- If the same material failure recurs, reassess the invariant and proof strategy before another patch.
