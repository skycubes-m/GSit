---
name: implementation-simplicity
description: Choose the smallest design that preserves the established contract and compatibility.
---

# Implementation simplicity

- Start from the observable requirement and its existing owner. Prefer a native platform or Java contract when it fits the supported range.
- Add abstractions only for an independent contract, reused policy, or lifecycle boundary. Avoid speculative frameworks and test-only production seams.
- Check callers, ownership, cancellation, recovery, and module boundaries before changing an interface or lifecycle.
- Keep a solution local when it satisfies the contract. Do not broaden work into unrelated cleanup or compatibility claims.
- A shorter patch is not simpler if it loses ordering, lifecycle handling, compatibility, or data safety.
