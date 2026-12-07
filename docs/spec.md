# What the lock client promises

This is the specification the verification work checks. It is written from
what the library documents (the README, the Javadoc on
`AmazonDynamoDBLockClient`, `LockItem`, `AcquireLockOptions`,
`ReleaseLockOptions` and `AmazonDynamoDBLockClientOptions`) and from what a Java
developer would reasonably expect from a class marked `@ThreadSafe` that hands
out `Closeable` lock handles. Where the documentation says nothing, the
expectation is marked *(expected)*.

Each property says how it is checked: **sim** is the random simulation
(`verification/.../LockSim.java`), **scenario** is an exact scripted test
(`BugScenarioTest`), **unit** is a JUnit 4 test in `src/test`.

## Words

- **Client**: one `AmazonDynamoDBLockClient` instance, with its owner name.
- **Lock**: one item in the lock table, named by partition key (and sort key).
- **Handle**: a `LockItem` returned by `acquireLock` or `tryAcquireLock`.
  Handles from `getLock` and `getLockFromDynamoDB` are not handles in this
  sense: they are read-only views.
- **Live handle**: a handle whose `isExpired()` returns `false`. The class
  Javadoc tells callers to use `isExpired()` to check that they still hold the
  lock, so "live" is what holding means to a caller.
- **Lease**: the `leaseDuration` stored on the lock. The holder counts it from
  just *before* its last successful write; a waiter counts it from just *after*
  it first read the current record version number (RVN).

## Assumptions

The properties hold only under these. Each is either documented or required by
the design; the simulation breaks some on purpose to show they are needed.

| | Assumption | Source |
|---|---|---|
| A1 | Conditional writes and consistent reads on one DynamoDB item are linearizable. | DynamoDB guarantee |
| A2 | Every client's clock (`System.nanoTime`) runs at the same **rate** as real time. Offsets do not matter. | Design; README "How we handle clock skew" covers offset only |
| A3 | *(Not needed.)* Owner names need not be unique: clients sharing one owner name, as with `withOwnerName(hostname)`, are safe because every write also checks the RVN. The simulation gives all clients one owner name in about 30 % of runs. | Checked |
| A4 | Record version numbers are unique. | Random UUIDs |
| A5 | Only this library writes the lock table, all clients agree on the key schema, and nobody edits lock items by hand. | Implied |
| A6 | Between a caller's `isExpired()` check and its use of the protected resource, no more than the remaining lease passes (no long GC pause or swap). | Inherent: there is no fencing token |
| A7 | `holdLockOnServiceUnavailable` is `false`. With `true`, two holders are allowed by design. | Option Javadoc |

A2 is the one users are most likely to miss. The README says clock skew is
safe, which is true for offsets. A clock that runs fast or slow by a fraction
ρ shifts a lease by up to about 2ρ × lease, and the library adds no margin.
The simulation's drift mode (`LockSimTest#clockRateDriftBreaksMutualExclusion`)
finds a P1 violation with 5 to 20 % drift (seed 4).

A6 is the classic limit of leases without fencing. The library cannot check
it; callers who need more must fence the protected resource themselves.

## Fault model

Faults the client must tolerate (the simulation injects all of them):
requests lost before they reach DynamoDB; responses lost after the write was
applied; throttling; HTTP 500 before or after the write; HTTP 503; the SDK
retrying any of these up to its attempt limit; slow calls of up to two leases;
a client cut off from the table forever (a crash, as others see it); and many
threads using one client at once.

## Properties

### Safety

**P1. Mutual exclusion.** For each lock, at most one live handle exists at any
moment, across all clients and threads.
*Source:* the library's purpose; class Javadoc examples. *Checked:* sim (after
every step), scenario, TLC (`MutualExclusion` in `verification/tla`), trace
validation; TLAPS proof in progress. *Needs:* A1 to A7.

**P2. Release frees the lock.** If `releaseLock` returns `true` (without
`bestEffort`), the handle is expired from then on, and the lock is released or
deleted in DynamoDB, so another client can acquire it without waiting a lease.
With `bestEffort`, `true` can also mean "the write failed and the lock will
expire", as its Javadoc says.
*Source:* `releaseLock` Javadoc. *Checked:* sim.

**P3. `false` means someone else had it.** If `releaseLock` returns `false`, the
lock was not this handle's to release (another owner or a newer RVN), and the
call changed nothing in DynamoDB. One exception the client cannot see: if an
attempt of the release was applied, another client acquired the freed lock, and
the SDK then retried the release, the retry fails its condition and the answer
is `false`. The handle is expired in every case (P4).
*Source:* `releaseLock` Javadoc ("false if someone else already stole the lock").
*Checked:* sim (fails on `false` after an applied write unless another client
wrote the lock since; counts that case as `releaseFalseRaced`), scenario. See
[release-returns-false-after-retried-delete](../bugs/release-returns-false-after-retried-delete.md).

**P4. A released handle stays dead.** Once `releaseLock` has been called on a
handle, whatever it returned or threw, the handle is expired and cannot be
heartbeated. *(expected)* The client stops heartbeating at that point already,
so a live handle would be a promise nobody keeps.
*Checked:* sim (through P1), scenario, unit.

### Liveness and stability (no faults)

**P5. A heartbeated lock is kept.** With the background heartbeat thread, no
faults, and calls much faster than the heartbeat period, a handle stays live
until `releaseLock` (or `close`) is called on it.
*Source:* README "as long as your JVM is running, your locks will not expire
until you call releaseLock() or lockItem.close()". *Checked:* sim (calm mode).

**P6. Stale locks are taken over, and waiters wait a lease.** If a holder stops
heartbeating (crash or cut-off), a waiter whose wait budget covers it acquires
the lock about one lease (plus a refresh period and call latency) after it first
saw the current RVN. A waiter without `shouldSkipBlockingWait` that found the lock
held does not give up before a lease has passed: "acquireLock/tryAcquireLock
will always poll DynamoDB for at least the leaseDuration period before giving up".
*Source:* README, `acquireLock` Javadoc. *Checked:* sim (lossy mode counts
takeovers; a run with none fails; a waiter that read a held, unchanged lock and
gave up early fails).

**P7. Free locks are acquired at once.** An absent or released lock is acquired
on the first attempt, without waiting a lease, unless another client wins the
conditional write. This includes the case where the client's own write was
applied and the SDK retried it.
*Source:* `acquireLock` Javadoc. *Checked:* scenario.

### Handles and threads

**P8. Handles are independent.** An operation on one handle (release, close,
heartbeat, ensure) never changes the state of another handle, including a newer
handle for the same lock held by the same client. *(expected)*
*Checked:* sim (stale-handle operations in calm mode, through P5), scenario, unit.

**P9. Session monitor.** The danger-zone callback runs at most once per
acquisition, only after `safeTimeWithoutHeartbeat` without a successful
heartbeat (or at the lease's end, if a heartbeat stored a shorter lease), never
after a release that returned `true`, before an unreleased lease runs out, and
is not stopped by operations on other handles.
*Source:* `AcquireLockOptions.withSessionMonitor` Javadoc. *Checked:* sim
(callbacks run on simulated threads), scenario, Fray (release race).

**P11. hasLock and reentrancy.** `hasLock(key)` is true only while the client
holds the lock through a live handle. An acquire with `withReentrant(true)`
returns the live handle the client already holds for that key, and a
non-reentrant acquire never returns an existing handle.
*Source:* `hasLock` and `withReentrant` Javadoc. *Checked:* sim.

**P12. Writes do what the options say.** An acquire uses `UpdateItem` exactly
when `updateExistingLockRecord` is set (else `PutItem`); a release deletes
exactly when `deleteLock` is set (else sets `isReleased`). After an acquire, the
handle's `getData()` equals the record's data (and the new data with
`replaceData`); after a heartbeat with data or `deleteData`, and after a release
with data, the record and the handle hold that data.
*Source:* option Javadoc. *Checked:* sim.

**P13. ensure.** `LockItem.ensure(t)` sends a heartbeat with lease `t` exactly
when less than `t` of the current lease is left, and otherwise does nothing.
*Source:* `ensure` Javadoc. *Checked:* sim.

**P15. A held lock is tracked.** A live handle whose acquisition still owns the lock in DynamoDB (its RVN, or one
its heartbeats wrote) is the `LockItem` the client keeps in its map, and so heartbeats. *(expected)* The client must
not silently stop keeping a lock it holds.
*Checked:* sim (every step, every mode), scenario.

**P16. bestEffort never throws.** A release with `bestEffort` returns instead of throwing, whatever DynamoDB answers.
*Source:* `ReleaseLockOptions.withBestEffort` ("any exception when calling DynamoDB will be ignored").
*Checked:* sim, scenario.

**P17. Views do not look held.** A `LockItem` from `getLock` for a lock this client does not hold reports
`isExpired() == true`, whatever the clock reads.
*Source:* `getLock` Javadoc. *Checked:* sim (with clock offsets near zero), scenario.

**P18. close() finishes the client.** After `close()` returns, the client tracks no lock, no session monitor is
registered, the heartbeat thread has stopped, and none of its handles is live, even with other threads acquiring,
heartbeating and releasing at the same time.
*Source:* `close()` Javadoc ("Releases all of the locks"). *Checked:* sim (a client closed mid-run), scenario.

**P19. A consistent acquire keeps the released data.** With `acquireReleasedLocksConsistently` and `replaceData =
false`, an acquire of a released lock keeps the data that lock held when it was taken.
*Source:* option Javadoc. *Checked:* sim, scenario.

**P10. Thread safety.** Any mix of calls from many threads on one client leaves
it in a state where P1 to P9 still hold, and no call throws an exception other
than the documented ones (`LockNotGrantedException`,
`LockCurrentlyUnavailableException`, AWS SDK exceptions, `InterruptedException`).
*Source:* `@ThreadSafe`. *Checked:* sim (two actors per client), Fray.

## Not covered

- Which data an acquirer sees when releases race acquires
  (`acquireReleasedLocksConsistently=false`). P12 checks that the handle and the
  record agree, not which owner's data should win.
- `getAllLocksFromDynamoDB`, `getLocksByPartitionKey`, table creation.
- Real DynamoDB behavior beyond what the fake models. `FakeContractTest` checks
  the fake against DynamoDB Local for every request the client sends in a
  random single-threaded run (with and without a sort key, including condition
  failures), but DynamoDB Local is itself a model of DynamoDB.
- Behavior under `holdLockOnServiceUnavailable = true` (A7).
