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
| Model checking | `verification/tla/LockProtocol.tla`, TLC | The protocol keeps P1 in every behavior of a small model |
| Trace validation | `LockTrace.tla`, `TraceValidationTest` | Every simulation run is a behavior of the TLA+ model |
| Proof | `LockInvariant.tla`, `LockProof.tla`, TLAPS | P1 for all sizes (in progress) |

## Running

```bash
scripts/check.sh --quick   # unit tests + simulation + scenarios, ~2 min
scripts/check.sh --full    # + integration and contract tests (Docker), Fray, sim mutants,
                           #   TLC, model mutants, trace validation, TLAPS, ~35 min
scripts/check.sh --all     # + PIT, ~55 min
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

Hand-written mutants (`scripts/sim_mutants.py`): 28 of 28 caught, including one that undoes each fix for a Specular candidate. They cover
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

## The TLA+ model

`verification/tla/LockProtocol.tla` models one lock as the client implements it.
The item is linearizable; clocks run at one rate (A2), so one global `now`
stands for every clock. An actor is a thread making one call at a time. Each
call is a request with a fresh id, and a write's id is the RVN it writes. A
request is applied at most once, at any time after it is sent (even after it
was answered), or never; its answer can be `ok` (only if applied), `err`, or
`ccf` (a failed condition, or an SDK retry of an applied write). After a `ccf`
the client may read the item back, as `writtenByThisRequest` does. A handle is
live while not relinquished and `now - lookup <= lease`. Owner names are left
out: every condition that checks the owner also checks the unique RVN.

The invariant is `MutualExclusion` (P1). `HeartbeatShrink` is a constant so the
model can describe the client before and after the fix it led to.

| Run | Config | Result |
|---|---|---|
| Client before the fix | `Small.cfg` (2 threads, 3 ids, time 0 to 3, leases 1 and 2) | P1 violated in 13 steps: [shorter-heartbeat-lease-overlap](../bugs/shorter-heartbeat-lease-overlap.md) |
| Client after the fix | `SmallFixed.cfg` | no error, 51 million states, about 7 minutes |
| Inductive invariant | `SmallInv.cfg` | `Inv` holds in all 51 million states, about 10 minutes |
| Larger model | `MCLockProtocol.cfg` (3 threads, 5 ids, time 0 to 6) | too big for exhaustive search (stopped after 25 minutes and 110 million states) |

`scripts/tla_mutants.py` applies 11 mistakes to the model (leases that start at
the reply, conditions without the RVN or released check, a waiter that steals at
exactly one lease, a release that does not relinquish, an `ok` for a lost write,
no heartbeat shrink, ...). TLC must find a P1 violation for each; all 11 are
caught, in 10 to 13 steps.

## Trace validation

The model and the code are kept together by checking real runs against the
model. With `-Dsim.tlaTraceDir`, the simulation logs every step in the model's
terms (`SimTrace`): reads at the attempt whose answer reached the client, sends
with their kind, condition and lease, the first attempt that reached the table
and whether its condition held, lost requests, answers, and every handle the
caller holds with its lease start and lease in global time.

`LockTrace.tla` replays a log through `LockProtocol`'s own actions. A log is
accepted only if every line is a step the model allows from the model's state,
and every `handle` line matches a live handle in the model exactly.
`TraceValidationTest` runs 20 calm and 20 lossy seeds and requires TLC to accept
all logs: 56 logs and about 26,000 lines, in about 2 minutes. A rejected log
reports the first line the model cannot take.

This catches the code drifting from the model: with the
`heartbeat-lease-starts-after-write` mutant in the client, TLC rejects the logs
at the first heartbeat (line 72 of 488) because the client's lease start no
longer matches the model's. It also catches the model drifting from the code: a
change to `LockProtocol.tla` that the client does not follow fails the same logs.

The model is more permissive than the code in two places, which keeps validation
sound (the model allows what the code does) but means validation does not check
them: a waiter's timer starts at the read's linearization, not its answer; and
any earlier observation of an RVN counts, not only the one in the current call.

## The proof

`LockInvariant.tla` states an inductive invariant `Inv`: 14 conjuncts, from
type facts to "a live handle owns the held item". In words: the owner of the
held item expires no later than send time plus lease of the write that made the
item's RVN; a waiter reads an RVN no earlier than it was sent and steals only
after more than its lease; a write that may still be adopted is still the item's
RVN, or has expired, or its handle is relinquished; and the item never returns
to a replaced RVN, so a request conditioned on an old RVN never applies. TLC
confirms `Inv` holds in every reachable state of the small model.

`LockProof.tla` is the TLAPS proof that `Inv` is inductive and implies
`MutualExclusion`, for any number of clients, threads, requests and leases.
**It is not finished.** Checked so far (141 obligations): the theorem's
structure, the initial state, stuttering, `Tick`, `SkipReadBack`, and the step
from `Inv` to P1. The other nine action lemmas are `OMITTED`. The SMT backend
times out on them as written, even on `Lose`, because of the size of the
record-valued state; each needs hand-written frame steps and per-conjunct
sub-steps. `scripts/lockproof_gen.py` generates the per-action, per-conjunct
structure and is the place to add them.

TLAPS 1.6.0-pre needs glibc 2.38; `scripts/tlaps.sh` runs it in an Ubuntu 24.04
container when the host's glibc is older.

## Specular

[Specular](https://github.com/marcbrooker/Specular) (an agent that writes TLA+ models of code, checks them, and tries
to reproduce what it finds) ran on this repository on 2026-12-07 with `--agent=kiro-cli`, starting from our model
(`--byom`, see `verification/specular/guidance.md`). It extended the model to the client's `locks` map, session
monitors, the observation cache, `close()`, lock data and several keys, and listed 17 candidates (D-1 to D-17). Its
model is kept in `verification/tla/specular/` for reference; it describes the code before the fixes below.

Each candidate was then checked against this repository's own tests. For most, the existing checks could not see the
problem, so new ones were added first; each confirmed candidate has a scenario that fails before its fix:

| Added | Catches |
|---|---|
| P15 oracle: a live handle that owns the lock is tracked | D-4 (lossy seed 6), D-1 (lossy seed 31), D-3 |
| P16 oracle: bestEffort never throws | D-15 (lossy seed 107) |
| P17 oracle and clock offsets near zero | D-11 (calm seed 2) |
| P18 oracle and a client closed mid-run | D-6 (lossy seed 23), D-7, D-8 |
| Session-monitor callbacks on simulated threads; P9 oracle | D-5, D-10 |
| P19 oracle; second releases with data | D-14 |
| More threads per client, 1-2 entry observation cache with up to 4 keys | D-1, D-17 |
| Fray test with a per-thread clock | D-12 (iteration 171) |

The fixes, and what became of the three candidates that are not bugs, are in `bugs/README.md`.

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
| [shorter-heartbeat-lease-overlap](../bugs/shorter-heartbeat-lease-overlap.md) | TLC on the TLA+ model, then a scenario on the real client |

Also fixed: a pre-existing timing flake in
`AmazonDynamoDBLockClientTest#acquireLock_withReentrantFalse_failsIfHoldingLock`
(commit `ae9ba35`).

## Limits

- The fake encodes beliefs about DynamoDB and the SDK. The contract test checks
  the table semantics against DynamoDB Local, not the SDK's retry behavior, which
  is modeled from its documentation.
- The simulation samples schedules. TLC is exhaustive only for small models, and
  the TLAPS proof is not finished.
- Trace validation checks the logged steps. Client logic that leaves no trace
  (the session monitor, `hasLock`, data) is checked by the simulation's oracle,
  not by the model.
- Session-monitor callbacks run on a platform thread outside the simulation, so
  the simulation checks only that monitors run without errors, not when the
  callback fires.
- `holdLockOnServiceUnavailable=true` is not simulated (it allows two holders by
  design).
