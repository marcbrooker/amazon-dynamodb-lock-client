# Bugs found by the verification work

One file per bug, written so the fix can be offered upstream to
[awslabs/amazon-dynamodb-lock-client](https://github.com/awslabs/amazon-dynamodb-lock-client)
on its own, without the simulator or the rest of the verification work.

Each file has:

- **What happens**: the behavior a user sees.
- **Reproduction**: a test that fails before the fix. Simulator tests live in
  `verification/` (run with JDK 25: `cd verification && mvn test -Dtest=...`).
  Where possible there is also a plain JUnit 4 test in `src/test` that upstream can take.
- **Cause**: the lines responsible.
- **Fix**: what changed, and the commit on this fork.
- **Upstream**: what a pull request to awslabs would contain.

| File | Property broken | Severity | Status |
|---|---|---|---|
| [shorter-heartbeat-lease-overlap.md](shorter-heartbeat-lease-overlap.md) | P1 | High | Fixed here |
| [stale-handle-drops-newer-lock.md](stale-handle-drops-newer-lock.md) | P5, P8 | Medium | Fixed here |
| [failed-release-leaves-handle-live.md](failed-release-leaves-handle-live.md) | P1 | High | Fixed here |
| [retried-write-reports-lost-lock.md](retried-write-reports-lost-lock.md) | P5, P7 | Medium | Fixed here |
| [session-monitor-dies-on-release-race.md](session-monitor-dies-on-release-race.md) | P9, P10 | Low | Fixed here |
| [update-acquire-keeps-old-data.md](update-acquire-keeps-old-data.md) | P12 | Low | Fixed here |
| [readme-clock-skew-claim.md](readme-clock-skew-claim.md) | P1 (A2) | Medium (docs) | Fixed here (README) |
| [release-returns-false-after-retried-delete.md](release-returns-false-after-retried-delete.md) | P3 | Low | Fixed here |

Severity: **High** means two holders at once (mutual exclusion broken).
**Medium** means a held lock is lost or a promise in the docs is broken, with no
second holder. **Low** means a wrong return value or message, or noise.

The properties (P1 to P10) and assumptions (A1 to A7) are in
[`docs/spec.md`](../docs/spec.md).
