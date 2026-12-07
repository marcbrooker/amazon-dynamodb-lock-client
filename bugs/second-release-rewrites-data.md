# Releasing an already released handle again rewrites the released lock's data

**Severity:** Low (wrong data passed to the next owner)
**Property:** P19
**Status:** fixed on this fork
**Found by:** Specular (candidate D-14); confirmed by a scenario

## What happens

`releaseLock` with data on a handle that is already released (a caller retrying, or two threads) wrote again: the
condition (owner and RVN) still held, so it replaced the released lock's data. An acquirer using
`acquireReleasedLocksConsistently` that read the first data then overwrote the second, and `releaseLock` had said
both releases took effect.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#releasingAReleasedHandleAgainDoesNotChangeItsData`.

## Fix

`releaseLock` on a handle whose release already succeeded returns `false` and writes nothing. A handle whose release
failed (relinquished, not released) can still be released again.
