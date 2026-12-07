# An acquire answered late replaces a newer acquisition of the same key

**Severity:** Medium (the newer holder's lock stops being heartbeated)
**Property:** P15, P8
**Status:** fixed on this fork
**Found by:** Specular (candidates D-1 and D-2); confirmed by the simulation's P15 check (lossy seed 31)

## What happens

Thread A of a client acquires key `k`; its write is applied but the answer is slow. Thread B of the same client waits
out A's lease and takes the lock. Then A's answer arrives, and A puts its (already expired) `LockItem` into `locks`,
replacing B's live one, and replaces B's session monitor (D-2). B is no longer heartbeated and `hasLock` reports A.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java#aLateAcquireAnswerDoesNotReplaceANewerAcquisition`: fails before the fix, passes after.

## Fix

An acquire whose new `LockItem` is already expired when its answer arrives throws `LockNotGrantedException` and
installs nothing (no `locks` entry, no session monitor). Its lease started before its write was sent, so another
thread can only have taken the lock after that lease ran out.
