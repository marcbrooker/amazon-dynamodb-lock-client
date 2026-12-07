# A getLock view of someone else's lock can report isExpired() == false

**Severity:** Medium (a caller following the Javadoc can believe it holds a lock it does not)
**Property:** P17
**Status:** fixed on this fork
**Found by:** Specular (candidate D-11); confirmed by the simulation's P17 check (calm seed 2, small clock offsets)

## What happens

`getLock` returns a read-only view of a lock this client does not hold, with the RVN cleared and the lookup time set
to 0. The Javadoc tells the caller to check `isExpired()` to see whether it has the lock. `isExpired()` is
`now - 0 > lease`, and `now` comes from `System.nanoTime()`, whose origin is arbitrary: it may be small, or negative.
Then the view reports `isExpired() == false`.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aGetLockViewIsExpiredEvenWithASmallClock` (a client whose clock starts at 0).

## Fix

The view is marked relinquished, so it is always expired and cannot be heartbeated.
