# releaseLock can return false after it released the lock

**Severity:** Low (wrong return value; safe since the fix in
[failed-release-leaves-handle-live.md](failed-release-leaves-handle-live.md))
**Property:** P3 (`false` means someone else had the lock, and this call changed nothing)
**Status:** open; not fixed here

## What happens

With `deleteLock=true` (the default), `releaseLock` sends a conditional
`DeleteItem`. If the first attempt is applied but its response is lost, the AWS
SDK retries. The item is gone, so the retry's condition
(`attribute_exists(pk) AND ownerName = :on AND rvn = :rvn`) fails, and
`releaseLock` returns `false`, which its Javadoc defines as "someone else
already stole the lock". The lock was in fact released by this call.

The `UpdateItem` form (`deleteLock=false`) does not have this problem: setting
`isReleased` does not change the condition, so the retry succeeds.

Callers that treat `false` as "I lost the lock while working" get a false alarm.

## Reproduction

`verification/.../BugScenarioTest#aRetriedDeleteThatAlreadyReleasedExpiresTheHandle`
shows the sequence. The simulation checks P3 in report-only mode by default
(`LockSim` counts it as `releaseFalseButApplied`); run with `-Dsim.strictP3=true`
to make it fail.

## Possible fixes

1. Count SDK attempts for the delete, with a per-request `MetricPublisher`
   (`CoreMetric.RETRY_COUNT`). On `ConditionalCheckFailedException` after a
   retry, read the item with a consistent read: if it is absent, an earlier
   attempt of this call may have deleted it. That is still ambiguous (another
   owner could have acquired and deleted it in between), so the method would
   need a third answer, which a `boolean` cannot give.
2. Release by update first (set `isReleased`, which is idempotent under
   retries), then delete with a condition on `isReleased` and the RVN. Two
   writes instead of one, but each answer is exact.
3. Document that `false` after a delete can also mean "released by an attempt
   whose answer was lost".

Option 2 is the cleanest. It changes the number of writes per release, so it
is worth asking upstream before doing it.
