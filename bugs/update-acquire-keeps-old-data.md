# Acquiring with updateExistingLockRecord keeps the previous owner's data

**Severity:** Low (wrong data on the lock; no second holder)
**Property:** P12 (the record and the handle agree on the lock's data)
**Status:** fixed on this fork

## What happens

`AcquireLockOptions.withReplaceData` is `true` by default, and its Javadoc
says it replaces the data stored with the lock. With no `withData`, an acquire
therefore means "this lock now has no data", and the returned `LockItem` says
so: `getData()` is empty.

With the default `PutItem` form that is what DynamoDB stores. With
`withUpdateExistingLockRecord(true)` the client sends an `UpdateItem` that
`SET`s only the attributes it has, so the old `data` attribute survives. The
handle says there is no data; the record still has the previous owner's data;
and the next client to acquire with `replaceData=false`, or to call `getLock`,
reads that stale data as if it were current.

## Reproduction

- `verification/.../BugScenarioTest#anUpdateAcquireWithoutDataClearsTheOldData`
- The random simulation: `LockSimTest#calm` seed 4 and `#lossy` seed 3 failed
  P12 ("acquired handle data Optional.empty but the record has ...") once the
  oracle compared the handle's data with the record.

## Cause

`upsertAndMonitorNewLock`, `upsertAndMonitorReleasedLock` and
`upsertAndMonitorExpiredLock`, in their `updateExistingLockRecord` branches,
build the update from the attributes of the new item only.

## Fix

When the new lock has no data, the update expression also removes `data`
(`... REMOVE #ir, #d`, or `... REMOVE #d` for a new lock). Removing an attribute
that is not there is a no-op in DynamoDB. The contract test against DynamoDB
Local and the integration tests pass with the change.

## Upstream

A small helper (`removeDataIfNone`) used in the three update branches, plus the
scenario rewritten as a JUnit 4 test against DynamoDB Local in
`BasicLockClientTests` (acquire with data, release without delete, acquire with
`updateExistingLockRecord` and no data, then `getLockFromDynamoDB` shows no
data).
