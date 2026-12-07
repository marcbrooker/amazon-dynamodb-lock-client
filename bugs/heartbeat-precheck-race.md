# A heartbeat in flight can make an item live again after another thread dropped it

**Severity:** Medium (a held lock stops being heartbeated)
**Property:** P15, P5
**Status:** fixed on this fork
**Found by:** Specular (candidate D-3); confirmed by a scenario on the simulated client

## What happens

`sendHeartbeat` checked `isExpired()` twice: once outside `synchronized (lockItem)` and once inside. A slow heartbeat
holds the monitor while its write is in flight. If its answer comes after the old lease ran out, another thread's
`sendHeartbeat` (or `ensure`) runs the outer check, sees the item expired, removes it from `locks` and kills its
monitor, then throws. The slow heartbeat then succeeds and the item is live again, but nothing heartbeats it.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aHeartbeatThatLandsAfterAnotherThreadGaveUpKeepsTheLockTracked`: fails before the fix,
passes after.

## Fix

The outer check is gone: the check and its clean-up run only under the item's monitor, after any in-flight heartbeat.
