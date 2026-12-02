---
name: test-audit
description: Audit requested test coverage for independent oracles, fidelity, and gaps.
---

# Test audit

Use for a bounded audit when the task requests review of existing tests or coverage.

- For each in-scope test, record its contract, independent oracle, regression sensitivity, and evidence fidelity.
- Identify mocks, synthetic protocol/server fixtures, and real Paper/Folia runs accurately; none substitutes for another.
- A tautological or implementation-mirroring assertion is a blocking finding, not a cleanup preference.
- Preserve tests that catch credible regressions. Consolidate only when an equally strong assertion retains all distinct sensitivity.
- Never weaken a failing assertion or add blanket retries to make the suite green. Establish whether the product, oracle, or environment failed.
- Report the bounded scope, evidence, uncertainty, and uncovered behaviors without inventing failures.
