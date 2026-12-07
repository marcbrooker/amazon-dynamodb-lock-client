# A heartbeat that was applied but failed makes the next heartbeat drop a held lock

**Severity:** Medium (a held lock is given up; no second holder)
**Property:** P15 (a live handle that owns the lock is tracked), P5
**Status:** fixed on this fork
**Found by:** Specular (candidate D-4); confirmed by the simulation's new P15 check (lossy seed 6)

## What happens

`sendHeartbeat` writes a new record version number (RVN), conditioned on the item's current one. If the write is
applied but the call fails (every answer lost, or HTTP 500 after the SDK's retries), the `LockItem` keeps the old RVN.
The next heartbeat's condition names that old RVN and fails. The read-back added by
[retried-write-reports-lost-lock](retried-write-reports-lost-lock.md) compares the item with *that* heartbeat's RVN
only, finds the earlier heartbeat's RVN instead, and reports "Someone else acquired the lock". The client drops the
lock and kills its monitor, while DynamoDB records it as this client's. A related path: if the read-back itself failed,
the lock was also dropped.

## Reproduction

- `verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aHeartbeatAppliedWithLostAnswersDoesNotDropTheLock`
- Simulation: `LockSimTest#lossy` seeds 6, 25 and 827 failed P15 before the fix.

## Fix

The `LockItem` remembers heartbeats whose calls failed since the last one known to succeed (RVN, send time, lease,
data). On a later condition failure, if the item holds one of those RVNs, the client adopts it (lease counted from that
heartbeat's send time) and heartbeats again. If the read-back fails, the exception propagates and the lock stays
tracked; the failed heartbeat is remembered too. The TLA+ model allows the adoption (`EarlierHb`); TLC with the
inductive invariant finds no error.
