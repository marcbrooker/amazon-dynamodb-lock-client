# A release that fails can leave the old LockItem looking held while someone else holds the lock

**Severity:** High (two holders at once)
**Property:** P1 (at most one live handle per lock)
**Status:** fixed on this fork

## What happens

`releaseLock` sends one conditional write (`UpdateItem` to set `isReleased`,
or `DeleteItem`). If that call fails in a way that does not say whether the
write took effect, `releaseLock` throws (or, for a retried delete, returns
`false`) and the `LockItem` stays as it was: `isExpired()` keeps returning
`false` for the rest of the lease.

But the write may have taken effect. Then the lock is free in DynamoDB, and
another client acquires it at once, because a released or deleted lock needs no
wait. For up to one lease both the old item and the new owner's item report
that they hold the lock. Code that checks `lockItem.isExpired()` before doing
work, as the class Javadoc recommends, can then run in two places at once.

Ways the write can take effect and still fail, all normal with the AWS SDK:

- The response is lost (socket or attempt timeout) and SDK retries are used up:
  `SdkClientException`. With `bestEffort=false` it is thrown to the caller.
- DynamoDB returns HTTP 500, which DynamoDB documents as "may or may not have
  succeeded". The `DynamoDbException` is not caught by `releaseLock` at all.
- A delete whose response is lost is retried by the SDK. The retry's condition
  fails because the item is already gone, so `releaseLock` returns `false`
  ("someone else stole it"), though this client released it. See
  [release-returns-false-after-retried-delete.md](release-returns-false-after-retried-delete.md).

`releaseLock` had already stopped heartbeating the item in all these cases
(it removes the lock from its map before writing), so nothing would keep the
lock alive anyway; only the item's own view was wrong.

## Reproduction

- `verification/.../BugScenarioTest#aReleaseThatFailsAfterItWasAppliedExpiresTheHandle`
  (500 after the update was applied)
- `verification/.../BugScenarioTest#aRetriedDeleteThatAlreadyReleasedExpiresTheHandle`
  (lost response, SDK retry, condition fails)
- `src/test/.../AmazonDynamoDBLockClientTest#releaseLock_whenWriteFails_itemIsExpired`
  and `#releaseLock_whenConditionFails_itemIsExpired` (JUnit 4, mocks)

The random simulation found it first: `LockSimTest#lossy`, seed 1, failed P1:
client c3's release got a 500 after it was applied, c2 acquired the lock 38 ms
later, and both items were live.

## Cause

In `AmazonDynamoDBLockClient.releaseLock`, `lockItem.markReleased()` runs only
after the write returns normally. Every other exit (exception, or `false` on
`ConditionalCheckFailedException`) leaves the item unmarked, and
`LockItem.isExpired()` then depends only on the lease clock.

## Fix

`releaseLock` now marks the item *relinquished* as soon as it starts, next to
the existing removal from the heartbeat map. A relinquished item:

- returns `true` from `isExpired()`,
- cannot be heartbeated (`sendHeartbeat` and `ensure` throw
  `LockNotGrantedException`),
- can still be passed to `releaseLock` again, to retry a failed release.

It is a separate flag from `isReleased` on purpose: the existing code keeps a
session monitor running when the release throws ("there may be existing
clients that depend on the monitor firing if they get exceptions from this
method"), and the monitor thread throws `IllegalStateException` on a released
item. That behavior is unchanged.

## Upstream

Change to `AmazonDynamoDBLockClient.releaseLock`, `sendHeartbeat`, and
`LockItem` (`relinquished` flag, `isExpired`, `ensure`), with the two JUnit 4
tests. The visible change: after a failed `releaseLock`, `isExpired()` is
`true`. A caller that kept using the item after a failed release was already
unprotected (no heartbeats were being sent), so this only makes the item say so.
