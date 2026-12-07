# A lease shortened below the safe time is lost without the session-monitor warning

**Severity:** Low
**Property:** P9 (the callback warns before an unreleased lease runs out)
**Status:** fixed on this fork
**Found by:** Specular (candidates D-10, D-16); confirmed by a scenario

## What happens

The danger zone starts `safeTimeWithoutHeartbeat` after the last heartbeat. A heartbeat (or `ensure`) can store a lease
shorter than that, and the lock then expires first: the callback never runs for a lock that was lost. Two comments in
`sendHeartbeat` claimed the callback "has already had its chance to fire" in that case (D-16).

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aLeaseShortenedBelowTheSafeTimeStillWarns`.

## Fix

The danger zone starts at the earlier of the safe time and the lease's end, and the monitor thread wakes at least once
per heartbeat period so it sees a lease that shrank while it slept. Comments corrected.
