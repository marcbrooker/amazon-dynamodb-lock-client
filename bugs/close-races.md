# close() can leave a lock held, a session monitor running, or the heartbeat thread alive

**Severity:** Medium
**Property:** P18 (after `close()`, nothing is tracked, monitored or heartbeated, and no handle is live)
**Status:** fixed on this fork
**Found by:** Specular (candidates D-6, D-7, D-8); confirmed by the simulation's P18 check and scenarios

## What happens

1. **D-6:** an acquire that finished after `close()` copied `locks` (or after it returned) left a live lock that no
   thread heartbeats: it lapses silently while the caller holds a live `LockItem`.
2. **D-7:** a release that failed during `close()` keeps its session monitor on purpose, so the monitor thread kept
   running after `close()` returned, and could fire.
3. **D-8:** if the thread calling `close()` was interrupted while joining the heartbeat thread, `close()` returned
   while that thread was still running.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java`: `anAcquireThatFinishesDuringCloseDoesNotLeaveAHeldLock`,
`closeStopsSessionMonitorsWhenAReleaseFails`, `closeWaitsForTheHeartbeatThreadEvenIfInterrupted`. All three fail
before the fix. The simulation now closes a client mid-run in about 30 % of runs; lossy seed 23 failed P18 first.

## Fix

`close()` sets `shuttingDown` first. `acquireLock` then refuses to start, and an acquire that lands during `close()`
releases its own lock and throws `LockNotGrantedException`; between the two, every lock is released by one of them.
After releasing, `close()` stops every session monitor that is left, then joins the heartbeat thread until it has
stopped, restoring the caller's interrupt flag afterwards.
