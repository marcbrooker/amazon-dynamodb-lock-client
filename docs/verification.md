# Verification

This fork checks the lock client against the properties in [`spec.md`](spec.md)
with four layers of testing. Bugs found are in [`../bugs/`](../bugs/), one file
each, ready to offer upstream.

| Layer | Where | What it checks |
|---|---|---|
| Simulation | `verification/.../LockSim.java`, `LockSimTest` | Real clients on simulated time, a fake DynamoDB with faults, an oracle for P1 to P13 after every step |
| Scenarios | `BugScenarioTest`, `LeaseTimingTest` | Exact, scripted fault sequences: one per bug, plus the lease timing rule |
| Contract | `FakeContractTest` | The fake table gives the same answers as DynamoDB Local |
| Concurrency | `verification/src/fray/.../LockClientFrayTest` | Real threads under [Fray](https://github.com/cmu-pasta/fray)'s controlled scheduler |
| Mutation | `scripts/sim_mutants.py`, PIT | The checks above notice when the client is broken |

## Running

```bash
scripts/check.sh --quick   # unit tests + simulation + scenarios, ~2 min
scripts/check.sh --full    # + integration and contract tests (Docker), Fray, sim mutants, ~20 min
scripts/check.sh --all     # + PIT, ~40 min
```

The original build (`pom.xml`, JUnit 4 and PowerMock) needs JDK 11; PowerMock
does not run on newer JDKs. `verification/` is a separate Maven project that
compiles `../src/main/java` itself with JDK 25. Set `JDK11_HOME` and
`JDK25_HOME`, or install them at `~/.local/opt/jdk11` and `~/.local/opt/jdk25`.

To replay one simulation seed: `cd verification && mvn test -Dtest=LockSimTest#lossy -Dsim.firstSeed=71 -Dsim.seeds=1`.
Add `-Dsim.argLine=-Dsim.fullTrace=true` to keep the whole trace.

## Seams in the client

The simulation needs to control time and randomness. Two package-private seams
were added (commit `3bff995`); the public API is unchanged:

- `LockClock`: every time read and every wait in the client, `LockItem` and
  `SessionMonitor` goes through the client's clock. The default is the old
  behavior (`LockClientUtils.millisecondTime()` and `Thread.sleep`).
- A record-version-number generator. The default is still `UUID.randomUUID()`
  in the client.

The client's existing package-private builder constructor already took a thread
factory, which the simulation uses to run the heartbeat and session-monitor
threads as simulated threads.

## The simulation

`SimWorld` runs every client thread as a virtual thread on **one** carrier
thread (`-Djdk.virtualThreadScheduler.parallelism=1`), so exactly one runs at a
time and threads switch only when they block. Simulated time moves only when
every thread is blocked. Wake-ups due at the same time are ordered by a seeded
random tie-break, so a seed picks the interleaving and replays it exactly
(`LockSimTest#deterministic` checks this with trace hashes). Java 24+ is needed:
before JEP 491 a virtual thread blocked inside `synchronized` pinned the only
carrier.

This is the Java counterpart of the turmoil simulation in lease-client. It cannot
switch threads between two plain memory accesses; Fray covers that.

`SimDynamoDb` is a linearizable table with an evaluator for the condition and
update expressions the client sends. Like DynamoDB it rejects undefined or
unused expression names and values, updates to key attributes, and (as a check
on the client) eventually consistent reads. Each connection models the AWS SDK
around a call: up to `maxAttempts` attempts, each of which can be lost before or
after it is applied, throttled, or answered with 500 or 503; slow calls up to two
leases; and a client cut off for good (a crash, as others see it).

`LockSim` starts 2 to 4 clients, 1 or 2 actor threads each, on 1 or 2 keys,
with or without a sort key, sometimes all sharing one owner name. Actors
acquire, hold, heartbeat, `ensure`, and release with random options; keep stale
handles and use them later; and crash. Modes:

- **calm**: no faults, short calls, equal clock rates. Every property, including
  P5 ("a heartbeated lock is kept").
- **lossy**: all faults and crashes.
- **drift**: clock rates differ by 5 to 20 %, one key, holders crash. Must break P1
  (`clockRateDriftBreaksMutualExclusion`), which shows assumption A2 is needed
  and that the P1 check works.

Each run uses 300 seeds per mode by default (`-Dsim.seeds`), about 20 seconds.

## Results

Simulation (after the fixes), 500 seeds per mode: no property violation except
the open P3 bug, which is counted (`releaseFalseButApplied`, 73 times in 500
lossy seeds) and fails only with `-Dsim.strictP3=true`.

Contract: about 430 requests per run agree between the fake and DynamoDB Local,
with and without a sort key, including condition failures for put, update and
delete.

Fray: 2000 interleavings for each of three tests. It found
[session-monitor-dies-on-release-race](../bugs/session-monitor-dies-on-release-race.md)
on the first iteration, which the simulation cannot reach.

Hand-written mutants (`scripts/sim_mutants.py`): 20 of 20 caught. They cover
lease timing (a lease that starts after the write, a waiter timer that starts
early, a doubled or halved lease), conditions without the RVN check, stealing
without waiting, eventually consistent reads, a slow heartbeat thread, a released
handle that stays live, a waiter that gives up early, and undoing each fix in
`bugs/`. Three were caught only by some seeds until `LeaseTimingTest` pinned
the timing rule; one (`heartbeat-ignores-rvn`) survived until the simulation
gave clients a shared owner name.

PIT (all default mutators on the client, `LockItem` and the options class,
tests `LockSimTest`, `BugScenarioTest`, `LeaseTimingTest`): 356 mutants, 225
killed (63 %), 80 % line coverage, about 17 minutes. The first run, before the
oracle checked data, write form, reentrancy and `ensure`, killed 55 %. The added
checks found [update-acquire-keeps-old-data](../bugs/update-acquire-keeps-old-data.md).
The survivors:

| Survivors | Count | Why |
|---|---|---|
| Not exercised: table admin, scan and query, `close`, `equals`, `toString` | 28 | Outside the spec; the original unit and integration tests cover some |
| Session-monitor plumbing | 15 | The simulation does not time callbacks (they run on a platform thread). Several are equivalent: since the monitor fix, a monitor exits on its own once its lock is released |
| Observation-cache eviction | 13 | The simulation never fills the 10,000-entry cache |
| `holdLockOnServiceUnavailable` | 9 | Not simulated (allows two holders by design) |
| Builders, getters, owner-name default | 15 | Configuration paths the simulation does not vary |
| Core methods (`acquireLock`, `sendHeartbeat`, `releaseLock`, `ensure`, `isExpired`, ...) | 51 | Mostly `>` versus `>=` on time (1 ms at simulated resolution, inside every latency margin, so effectively equivalent), arithmetic in error messages, and removals on paths where the lock is already lost (the next heartbeat removes it again). A few are real gaps: the `LockCurrentlyUnavailableException` branch for a skip-blocking acquire that loses a race is rarely reached |

The hand mutants are the stronger check for safety: every one of them breaks
P1 to P13 in a way a user would notice, and all 20 are caught.

## What found what

| Bug | Found by |
|---|---|
| [stale-handle-drops-newer-lock](../bugs/stale-handle-drops-newer-lock.md) | simulation, calm seed 17 (P5) |
| [failed-release-leaves-handle-live](../bugs/failed-release-leaves-handle-live.md) | simulation, lossy seed 1 (P1) |
| [retried-write-reports-lost-lock](../bugs/retried-write-reports-lost-lock.md) | reading the write paths against SDK retries, then scenarios |
| [release-returns-false-after-retried-delete](../bugs/release-returns-false-after-retried-delete.md) | simulation (P3), open |
| [session-monitor-dies-on-release-race](../bugs/session-monitor-dies-on-release-race.md) | Fray |
| [update-acquire-keeps-old-data](../bugs/update-acquire-keeps-old-data.md) | simulation, calm seed 4 (P12, added after PIT) |
| [readme-clock-skew-claim](../bugs/readme-clock-skew-claim.md) | spec review, confirmed by drift mode |

Also fixed: a pre-existing timing flake in
`AmazonDynamoDBLockClientTest#acquireLock_withReentrantFalse_failsIfHoldingLock`
(commit `ae9ba35`).

## Limits

- The fake encodes beliefs about DynamoDB and the SDK. The contract test checks
  the table semantics against DynamoDB Local, not the SDK's retry behavior, which
  is modeled from its documentation.
- The simulation samples schedules; it proves nothing. Model checking (TLA+) and
  proof are the next phases.
- Session-monitor callbacks run on a platform thread outside the simulation, so
  the simulation checks only that monitors run without errors, not when the
  callback fires.
- `holdLockOnServiceUnavailable=true` is not simulated (it allows two holders by
  design).
