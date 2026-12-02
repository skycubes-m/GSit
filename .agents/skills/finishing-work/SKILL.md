---
name: finishing-work
description: Verify the final diff and report exact checks, status, and limitations.
---

# Finishing work

1. Compare tracked and untracked changes with the requested scope and exact base.
2. Derive expected checks from the current repository configuration; a mergeable flag is not a passing check.
3. Re-run affected checks after the final edit and identify the revision they cover.
4. Check documentation and skills for valid front matter, links, scope, private identifiers, and whitespace.
5. Report checks as passed, failed, pending, absent, skipped, or not run. Do not call missing evidence a pass.
6. Preserve normal commit signing and distinguish build, test, server, and client evidence.
7. Keep opening or updating a PR separate from recommending a merge. Do not merge without authorization.
