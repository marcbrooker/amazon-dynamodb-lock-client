# releaseLock can return false after it released the lock

**Severity:** Low (wrong return value; safe since the fix in
[failed-release-leaves-handle-live.md](failed-release-leaves-handle-live.md))
**Property:** P3 (`false` means someone else had the lock, and this call changed nothing)
**Status:** fixed on this fork (option 2 below)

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

- `verification/.../BugScenarioTest#aRetriedReleaseThatAlreadyDeletedReturnsTrue`:
  the delete's first attempt is applied, its answer lost, and the retry fails
  its condition. It returned `false` before the fix.
- The simulation counted 70 such releases in 500 lossy seeds before the fix.
  P3 is now a hard check (`releaseFalseButApplied` fails the run).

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

Option 2 is the cleanest, and is what this fork does. It changes the number of
writes for a delete-release from one to two, so it is worth raising upstream.

## Fix

`releaseLock` always first sets `isReleased` with the usual owner-and-RVN
condition. A retry of that update succeeds again, so `false` now only means
the condition really failed. With `deleteLock`, it then deletes the item on
condition that the RVN is still this lock's and the item is still released. A
condition failure there means another client acquired the released lock first
(or an earlier attempt of the delete was applied); any other error leaves the
item in the table, marked released. In both cases the release stands and
`releaseLock` returns `true`.

The TLA+ model follows the code: a delete's condition now also requires
`rel`. TLC, the contract test against DynamoDB Local and the integration tests
pass with the change.

## What is left

One case stays ambiguous, and no single answer from DynamoDB can resolve it: a
release update is applied, its answer is lost, another client acquires the now
free lock, and then the SDK retries the update, which fails its condition. The
client sees exactly what it would see if the other client had taken the lock
before the release. The simulation now fails on `false` after an applied write
unless another client wrote the lock in between, and counts that case
(`releaseFalseRaced`: 45 in 500 lossy seeds, against 70 wrong answers in the
same seeds before the fix). Telling the two apart needs the SDK's attempt count
for the call (a per-request `MetricPublisher`), and even then the answer would
be "maybe", which a `boolean` cannot say.
