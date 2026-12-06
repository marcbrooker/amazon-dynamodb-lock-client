# Using an old LockItem silently drops a newer lock on the same key

**Severity:** Medium (a held lock is lost; no second holder)
**Properties:** P5 (a heartbeated lock is kept), P8 (handles are independent)
**Status:** fixed on this fork

## What happens

A client acquires key `k` and gets `LockItem first`. It releases it, or loses
it, and acquires `k` again, getting `LockItem second`. Then some code calls
`releaseLock(first)`, `first.close()`, `sendHeartbeat(first)` or
`first.ensure(...)`. A common way to get there is a `try`/`finally` or
try-with-resources around an acquire that is retried.

The call on `first` returns `false` or throws `LockNotGrantedException`, as
expected. But it also:

- stops the background heartbeats for `second`, so `second` expires one lease
  later and another client takes the lock, and
- stops `second`'s session monitor, so its danger-zone callback never fires.

The holder of `second` is never told. `second.isExpired()` turns `true` after a
lease, which is the only sign.

## Reproduction

`verification/src/test/java/com/amazonaws/services/dynamodbv2/BugScenarioTest.java`:

- `releasingAStaleHandleKeepsTheNewerLock`
- `heartbeatingAStaleHandleKeepsTheNewerLock`
- `releasingAStaleHandleKeepsTheNewerSessionMonitor`

The random simulation found it first: `LockSimTest#calm`, seed 17, failed P5
("a heartbeated lock expired before release, with no faults") after a
"stale release" on an old handle.

## Cause

`AmazonDynamoDBLockClient` keeps its held locks in `locks` and its monitor
threads in `sessionMonitors`, both keyed by the lock's key. Every path that
abandons a `LockItem` removed by key:

```java
this.locks.remove(lockItem.getUniqueIdentifier());
this.removeKillSessionMonitor(lockItem.getUniqueIdentifier());
```

in `releaseLock` and in the three failure paths of `sendHeartbeat`. When the
key has since been acquired again, those entries belong to the newer `LockItem`.

A first attempt at a fix, `locks.remove(id, lockItem)`, is not enough:
`ConcurrentHashMap.remove(key, value)` uses `equals`, and `LockItem.equals`
compares key, sort key and owner name, so `first.equals(second)` is `true`.

## Fix

- `removeLock(LockItem)` removes the map entry only if it is the same object:
  `locks.computeIfPresent(id, (k, v) -> v == lockItem ? null : v)`.
- Each `LockItem` remembers its own session monitor thread, and
  `removeKillSessionMonitor(LockItem)` stops that thread only if it is still the
  one registered for the key. Replacing a monitor on a new acquisition still
  goes by key, as before.

## Upstream

A pull request needs only the change to `AmazonDynamoDBLockClient.java` and
`LockItem.java`, plus a JUnit 4 test in `AmazonDynamoDBLockClientTest` using
the existing mocks: acquire, release, acquire again, release the first item,
then check `hasLock` is still `true` and the heartbeat thread still sends
`UpdateItem` for the second item.
