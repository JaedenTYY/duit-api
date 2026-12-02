# Contributing to Duit

Use the private [Duit — Engineering & Product Management](https://github.com/users/JaedenTYY/projects/4)
board owned by `JaedenTYY` (Project #4) for both `JaedenTYY/duit-api` and
`JaedenTYY/duit-web`. This is the sole project board for both repositories.
Keep both repositories linked. The issue tracks scope, acceptance criteria
and evidence. The board tracks work status and scheduling across repositories.

## Before implementation

- Find the corresponding issue first. Search both repositories and Project #4
  for duplicates. If there is no match, create a scoped issue with testable
  acceptance criteria. Use `duit-web` for UI, browser and accessibility work
  and `duit-api` for API, auth enforcement, persistence, providers, deployment
  and recovery. For cross-repository work, choose one lead issue and link
  related items where both audiences have access.
- Ensure the issue is linked to Project #4. Set its Work Type, Component,
  Priority and Status. Use P0 for urgent critical failures, P1 for high-impact
  work or release gates, P2 for normal verified work, and P3 for lower-impact
  improvements. Use Severity for defects and security findings. Leave effort,
  dates and iteration empty until agreed.
- For a confirmed bug, record the affected release, environment, reproduction
  steps, expected and actual behavior, and redacted evidence. Track unverified
  findings as investigations. For a feature, record the problem, user value,
  scope, exclusions and acceptance criteria.

## During implementation

Move the issue to In Progress when implementation starts. Branch from the
appropriate integration branch and include the issue number, for example
`fix/123-session-timeout`. The same pattern works for `feat/`, `refactor/`,
`docs/`, `test/` and `chore/`.

Post meaningful progress or blockers on the issue. Record defects outside the
approved scope as separate issues after checking for duplicates. Get approval
before expanding implementation scope.

| Status | When to use it |
| --- | --- |
| Backlog | Work awaits scope or prioritization. |
| Ready | Scope, acceptance criteria, dependencies and verification steps are clear. |
| In Progress | Implementation has started. |
| In Review | Changes or verification evidence are ready for review. |
| Blocked | An identified dependency, approval or missing input prevents progress. |
| Done | Acceptance criteria and required checks passed, evidence is linked, and the issue is closed. |

## Pull requests and completion

- Reference the issue in the PR and explicitly add the PR to Project #4. Move
  both the issue and PR to In Review when the work is ready. Include testing,
  security and acceptance evidence relevant to the change.
- Use a closing keyword such as `Closes #123` only when the PR satisfies all
  acceptance criteria. Use a plain reference such as `Refs #123` for partial
  work. Use `OWNER/REPO#123` across repositories where both audiences have
  access.
- Verify acceptance criteria and required CI checks. Record relevant security,
  contract, rollout and rollback evidence. Close the issue explicitly when
  its work is complete, then set its Project #4 item to Done. Keep unresolved
  issues open.
- When an issue is reopened, manually return its card to Backlog, Ready or
  In Progress as appropriate. Verify issue and project state after each
  transition, including automation-driven updates.

Keep credentials, sensitive logs and financial data out of GitHub. Use
synthetic or redacted evidence and follow [the security policy](SECURITY.md)
for suspected vulnerabilities. Preserve the approved release qualification
and deployment approval requirements. Live staging gates require live evidence.

The API integration branch is `main`.
