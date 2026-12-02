---
name: collaboration-workflow
description: Keep Git work, authorship, and GitHub changes within the requested scope.
---

# Collaboration workflow

- Verify the actual checkout, branch, remote, base, and existing PR before making changes.
- Keep each change within the explicitly named repository and authorized task. Visibility of other resources is not permission to edit them.
- Open only the PRs explicitly requested. Do not open or close issues, create extra review threads, or merge without authorization.
- Do not launch autonomous agents unless the user explicitly authorizes delegation.
- Preserve configured commit signing; never bypass it to produce a commit.
- Before publishing, inspect the complete staged diff and all visible PR text for credentials, private paths, or unrelated project identifiers.
- Use the repository's required authorship footer only after verifying the active model and authenticated account.
