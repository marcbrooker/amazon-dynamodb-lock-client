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

### From the Specular run (candidates D-1 to D-17)

| File | Property broken | Severity | Status |
|---|---|---|---|
| [isexpired-torn-read.md](isexpired-torn-read.md) | P1 | High | Fixed here |
| [failed-heartbeat-applied-drops-lock.md](failed-heartbeat-applied-drops-lock.md) | P15, P5 | Medium | Fixed here |
| [heartbeat-precheck-race.md](heartbeat-precheck-race.md) | P15, P5 | Medium | Fixed here |
| [late-acquire-replaces-newer-lock.md](late-acquire-replaces-newer-lock.md) | P15, P8 | Medium | Fixed here |
| [close-races.md](close-races.md) | P18 | Medium | Fixed here |
| [getlock-view-looks-held.md](getlock-view-looks-held.md) | P17 | Medium | Fixed here |
| [besteffort-release-throws.md](besteffort-release-throws.md) | P16 | Low | Fixed here |
| [session-monitor-misses-short-lease.md](session-monitor-misses-short-lease.md) | P9 | Low | Fixed here |
| [session-monitor-killed-after-failed-release.md](session-monitor-killed-after-failed-release.md) | P9 | Low | Fixed here |
| [second-release-rewrites-data.md](second-release-rewrites-data.md) | P19 | Low | Fixed here |

Specular candidates by outcome:

| Candidate | Outcome |
|---|---|
| D-1, D-2 | [late-acquire-replaces-newer-lock](late-acquire-replaces-newer-lock.md) |
| D-3 | [heartbeat-precheck-race](heartbeat-precheck-race.md) |
| D-4 | [failed-heartbeat-applied-drops-lock](failed-heartbeat-applied-drops-lock.md) |
| D-5 | [session-monitor-killed-after-failed-release](session-monitor-killed-after-failed-release.md) |
| D-6, D-7, D-8 | [close-races](close-races.md) |
| D-9 | Not a bug: after `releaseLock` returns `false` the lock is lost, so a later danger-zone callback is a fair warning |
| D-10, D-16 | [session-monitor-misses-short-lease](session-monitor-misses-short-lease.md) |
| D-11 | [getlock-view-looks-held](getlock-view-looks-held.md) |
| D-12 | [isexpired-torn-read](isexpired-torn-read.md) |
| D-13 | Documented: without `acquireReleasedLocksConsistently` an acquire may keep data a newer release replaced (the option exists for this); the simulation counts it as `staleDataInherited` |
| D-14 | [second-release-rewrites-data](second-release-rewrites-data.md) |
| D-15 | [besteffort-release-throws](besteffort-release-throws.md) |
| D-17 | Documented: `withMaxLockObservationCacheSize` says an evicted observation must be seen again; a cache smaller than the number of keys polled with `shouldSkipBlockingWait` can starve them. Not changed |

Severity: **High** means two holders at once (mutual exclusion broken).
**Medium** means a held lock is lost or a promise in the docs is broken, with no
second holder. **Low** means a wrong return value or message, or noise.

The properties (P1 to P19) and assumptions (A1 to A7) are in
[`docs/spec.md`](../docs/spec.md).
