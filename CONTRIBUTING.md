# Contributing to Duit

Use the account-level **Duit — Engineering & Product Management** project to
coordinate both repositories. The repository issue owns the requirements,
acceptance criteria and evidence. The project owns cross-repository workflow
status and scheduling. A repository milestone groups work locally.

## File and triage work

- Search both repositories and the project before opening an issue. Report
  user interface, browser and accessibility work in `duit-web`. Report API,
  auth enforcement, persistence, providers, deployment and recovery in
  `duit-api`. Choose one lead issue for cross-repository work and link
  dependent items where appropriate.
- For a bug, record the affected release, environment, reproduction steps,
  expected and actual behavior, and redacted evidence. For a feature, record
  the problem, user value, scope, exclusions and verifiable acceptance criteria.
- Record P0 for urgent critical failures, P1 for high-impact work or a release
  gate, P2 for normal verified work, and P3 for lower-impact improvements.
  Use Severity for defects or security findings. Leave unknown priority,
  effort, dates and iteration empty. Use the standard repository type and
  priority labels when the issue is triaged and keep them aligned with the
  project fields.
- Use synthetic data in issues and PRs. Follow [the security policy](SECURITY.md)
  for suspected vulnerabilities. Keep credentials and private financial data
  out of all issues, PRs and project items.

## Move work through the project

| Status | When to use it |
| --- | --- |
| Backlog | The need is recorded and awaits scope or prioritization. |
| Ready | The issue meets the Definition of Ready. |
| In Progress | Implementation or verification is underway. |
| In Review | The changes or evidence are ready for review. |
| Blocked | An identified dependency, approval or missing input prevents progress. |
| Done | The Definition of Done is met and evidence is linked. |

**Definition of Ready.** The problem and scope are clear, acceptance criteria
are testable, and dependencies and verification steps are known.

**Definition of Done.** Acceptance criteria and applicable checks passed.
Review, relevant security or contract impacts, rollout and rollback are
accounted for. The issue links to evidence and changes. Live staging gates
require live staging evidence.

## Branches and pull requests

Before significant implementation, identify or create the issue and add it
to the project. Branch from the appropriate integration branch. Use an
issue-number prefix when practical, for example `fix/123-session-timeout`.
The same pattern works for `feat/`, `refactor/`, `docs/`, `test/` and
`chore/`. Preserve established branch and release conventions.

Link the issue in the PR. Use GitHub closing keywords only when the PR fully
addresses the issue and closes it in GitHub. Use `Refs #123` for partial
work. On non-default integration branches, verify issue closure manually
after the work meets the acceptance criteria. In cross-repository references,
use `OWNER/REPO#123` when both audiences can access the issue. Check the
project status and attach verification evidence before closing the issue.

The API integration branch is `main`. Keep release qualification and deployment
approval separate from routine issue closure.
