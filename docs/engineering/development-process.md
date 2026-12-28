# Development Process

## Definition of ready

A non-trivial implementation issue is ready when it has:

- a concrete problem statement and user/engineering impact;
- explicit scope and non-goals;
- acceptance/exit criteria;
- the authoritative contract or an ADR requirement identified;
- known lifecycle, source-fidelity, security, compatibility, and migration risks called out where relevant;
- expected validation/evidence described.

If the architecture contract is unknown, create a spike or ADR issue instead of encoding another accidental design.

## Implementation

- [Agent instructions](../../AGENTS.md) identify the shared execution and recovery reference for governed maintainer work; this document owns domain-specific readiness and review criteria, not a competing generic lifecycle.
- Branch from current `main`.
- One independently reviewable purpose per PR.
- Do not preserve bootstrap implementation solely to reduce diff size.
- Do not combine cleanup, architecture migration, feature behavior, and release work unless they are inseparable for correctness.
- Add diagnostics at ownership/failure boundaries, not arbitrary verbose logging.
- Preserve unrelated user changes.

## Definition of done

A change is done only when:

- exit criteria are demonstrably satisfied;
- changed contracts and failure paths have appropriate tests/evidence;
- resource ownership/disposal is explicit;
- error handling and diagnostics are actionable;
- security/compatibility implications have been addressed;
- stale code, flags, shims, and comments introduced or obsoleted by the change are removed;
- documentation/evidence matches implementation;
- applicable native CI checks pass;
- substantive review and required approvals are satisfied.

Agent completion, a green CI icon, or a successful happy-path demo is not definition-of-done evidence by itself.

## Review and merge

Review relevant changes and unresolved defects according to the [repository review-evidence rules](../../AGENTS.md#repository-governance), check current native mergeability and required checks, and squash with a guarded current HEAD. No mandatory history rewrite, composition certificate or indiscriminate review repeat on an unaffected base change. Revalidate material changes or conflicts, qualify the current candidate and required final-review freshness under the adopted shared policy, and never bypass live rules. Prior results describe their actual execution, not fresh proof of a materially changed candidate; retain release-source and artifact identity.

After merge verify:

1. GitHub reports the PR merged;
2. the squash commit exists on `main`;
3. `main` moved to the expected result;
4. the linked issue exit criteria remain satisfied.

## Release

Release/publication is never an automatic continuation of merge. Follow `../release/process.md`.
