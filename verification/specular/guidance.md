# Target-Specific Modeling Guidance: amazon-dynamodb-lock-client

## Required

### Goal

- Find correctness bugs in the lock client that the existing verification misses. The existing work
  (docs/spec.md, docs/verification.md, verification/tla/) models one lock, threads that make one call at a
  time, and lease timing. It leaves out the session monitor, `hasLock`, lock data, the background heartbeat
  thread's loop, `close()`, and the observation cache used by `shouldSkipBlockingWait`. Bugs there, or in how
  those parts interact with the modeled protocol, are the target.

### Scope

- In scope: `src/main/java/com/amazonaws/services/dynamodbv2/AmazonDynamoDBLockClient.java`, `LockItem.java`,
  `SessionMonitor.java`, the option classes, and their use of DynamoDB through the AWS SDK v2.
- Boundaries/exclusions: table creation and description, `getAllLocksFromDynamoDB`, `getLocksByPartitionKey`.
  `holdLockOnServiceUnavailable = true` (it allows two holders by design). The `verification/` directory is
  test code, not the target.

### Priority Questions

1. When several threads of one client acquire, heartbeat, release and close the same and different keys at
   once, can two `LockItem`s be live for one lock, or can a held lock stop being heartbeated?
   Expected behavior: at most one live handle per lock across all clients and threads (P1); a lock the
   background thread heartbeats stays held until released (P5).
2. When `shouldSkipBlockingWait` is used, can the `notMyLocks` observation cache (its eviction, its size limit,
   a reused key, a released and re-acquired key) let a client take a lock another client still holds?
   Expected behavior: a skip-blocking acquire takes a held lock only after it has seen the same record version
   number unchanged for more than its lease.
3. When `close()` runs while other threads acquire, heartbeat or release, can a lock stay held in DynamoDB with
   no one heartbeating it and the client reporting it released, or the reverse?
   Expected behavior: after `close()` returns, the client holds no locks and its threads have stopped.
4. When the session monitor's callback, a heartbeat, a release and a re-acquire of the same key interleave,
   can the callback fire for the wrong acquisition, fire twice, or never fire for a lock that entered its
   danger zone?
   Expected behavior: the callback runs at most once per acquisition, only after `safeTimeWithoutHeartbeat`
   without a successful heartbeat (P9).
5. When the AWS SDK retries a write whose earlier attempt was applied (lost response, HTTP 500), can any
   method return a result that does not match what DynamoDB holds?
   Expected behavior: docs/spec.md P2, P3, P4, P7 and P12.

### Must-cover Interactions

- Background heartbeat thread ↔ caller threads: `run()` copies `locks`, then calls `sendHeartbeat` on each
  item while callers release or re-acquire the same keys.
- `releaseLock` ↔ `sendHeartbeat` ↔ session monitor thread, all synchronized on one `LockItem`, plus the
  `locks` and `sessionMonitors` maps keyed by lock id.
- `acquireLock` (reentrant, skip-blocking, update-existing-record and consistent-release options) ↔ another
  client's heartbeat and release on the same item.
- Consider: SDK retries of applied writes, lost responses, slow calls, thread interrupts during waits,
  `close()` concurrent with everything else.

### Assumptions

- DynamoDB conditional writes and consistent reads on one item are linearizable.
- Clocks run at the same rate; offsets do not matter (README "How we handle clock skew").
- No process pause longer than the remaining lease between `isExpired()` and the protected work.

## Optional

### Known Incidents and References

- `bugs/`: eight bugs already found and fixed on this fork. Do not report these again; do look for their
  relatives.
- `docs/spec.md`: properties P1 to P14 and assumptions A1 to A7.

### Suggested Starting Points

- `AmazonDynamoDBLockClient.run()`: the heartbeat loop and its shutdown.
- `AmazonDynamoDBLockClient.observedLockIsExpired` and `evictNotMyLocks`.
- `AmazonDynamoDBLockClient.close()` and `releaseAllLocks()`.
- `AmazonDynamoDBLockClient.lockSessionMonitorChecker`, `tryAddSessionMonitor`, `removeKillSessionMonitor`.

### Additional Exploration

- Data consistency across owners with `acquireReleasedLocksConsistently = false`.
- Behavior when a `LockItem` from `getLock` (read-only view) is passed to `releaseLock` or `sendHeartbeat`.
