# isExpired() can see half of a heartbeat's update and report an expired lock live

**Severity:** High (a holder can believe it holds the lock after its lease ended)
**Property:** P1
**Status:** fixed on this fork
**Found by:** Specular (candidate D-12; its trace validation rejected one of its harness logs); confirmed by Fray

## What happens

`LockItem` kept the lookup time and the lease in two `AtomicLong`s, and `updateRecordVersionNumber` set them one after
the other. `isExpired()` reads both without the item's monitor. With a heartbeat that shortens the lease (the
shrink from [shorter-heartbeat-lease-overlap](shorter-heartbeat-lease-overlap.md) first lowers the lease, then the
answer sets the new lookup time), a reader between the two stores combines the new lookup time with the old, longer
lease and reports a live lock that every consistent view says is expired.

## Reproduction

`verification/src/fray/java/com/amazonaws/services/dynamodbv2/LockClientFrayTest.java#isExpiredNeverSeesHalfAnUpdate` (run with `cd verification && mvn test -Pfray`). Fray
found the interleaving at iteration 171 before the fix; 2000 iterations pass after it.

## Fix

The lookup time and lease are one immutable value in an `AtomicReference`, replaced in a single step. Every reader
(`isExpired`, `ensure`, the danger-zone computation, the getters) reads one snapshot.
