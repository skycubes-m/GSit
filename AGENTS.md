# Repository guidance

Use the checked-out source, build files, and exact target revision as the authority. Keep observed behavior, required evidence, assumptions, and proposals distinct. For structural exploration, use the codebase graph when available and verify its coverage; use source search for literals and excluded paths.

Read the smallest relevant skill under `.agents/skills/` before applying its workflow. Keep changes within the requested repository and scope. Skills do not authorize product, dependency, compatibility, descriptor, build-policy, CI, or publication changes.

## Local skills

| Skill | Use when |
| --- | --- |
| [addressing-feedback](.agents/skills/addressing-feedback/SKILL.md) | Resolving review findings against current source and evidence. |
| [build-toolchains](.agents/skills/build-toolchains/SKILL.md) | Changing or verifying Java, Gradle, server, or build identities. |
| [collaboration-workflow](.agents/skills/collaboration-workflow/SKILL.md) | Working with branches, commits, or GitHub artifacts. |
| [finishing-work](.agents/skills/finishing-work/SKILL.md) | Checking the final diff, verification, and handoff. |
| [folia-region-safety](.agents/skills/folia-region-safety/SKILL.md) | Accessing Paper/Folia entities, locations, and shared state. |
| [implementation-simplicity](.agents/skills/implementation-simplicity/SKILL.md) | Selecting an API, ownership boundary, or abstraction. |
| [test-architecture](.agents/skills/test-architecture/SKILL.md) | Adding tests or integration evidence. |
| [test-audit](.agents/skills/test-audit/SKILL.md) | Reviewing existing tests when the task requests an audit. |

## Git and publication

- Preserve the configured commit-signing policy. If signing fails, report the exact error; do not bypass it.
- Open or close issues, publish additional PRs, and merge only when the user explicitly authorizes that action.
- Keep credentials, private paths, unrelated project identifiers, and machine-local artifacts out of committed files and GitHub text.
