# A heartbeat that shortens the lease, with its answer lost, lets two clients hold the lock

**Severity:** High (two holders at once)
**Property:** P1
**Status:** fixed on this fork

## What happens

A holder extends its lease, with `LockItem.ensure(...)` or
`sendHeartbeat(...withLeaseDurationToEnsure(...))`. Its `LockItem` now counts on
the long lease. Then a heartbeat stores a *shorter* lease: the background
thread always sends the client's default lease, and a caller can pass any lease
to `sendHeartbeat`.

If that heartbeat is applied but its answer is lost (timeout, HTTP 500), the
client keeps its old view: old lookup time, long lease. The record in DynamoDB
now has a new RVN and the short lease. A waiter that reads the new record waits
only the short lease, then takes the lock. The old holder's `isExpired()` is
still `false` until the long lease runs out. Both hold the lock.

The next heartbeat cannot repair it: its condition uses the old RVN, fails, and
the read-back (from [retried-write-reports-lost-lock](retried-write-reports-lost-lock.md))
finds an RVN that is not this request's, so the client drops the lock from its
map, but the `LockItem` stays live.

## Reproduction

- TLC found it on the TLA+ model (`verification/tla/LockProtocol.tla` with
  `HeartbeatShrink = FALSE`, config `Small.cfg`), in 13 steps: acquire with
  lease 2, heartbeat with lease 1 applied and answered with an error, another
  client reads, waits 1, takes the lock while the first handle is live.
- `verification/.../BugScenarioTest#aHeartbeatThatShortensTheLeaseShortensTheHandleFirst`
  reproduces it on the real client: `sendHeartbeat` with a lease of 3 × default,
  then a default heartbeat whose response is lost.

The random simulation had not found it: it needs an `ensure` or long-lease
heartbeat, then a lost answer to the next shorter one, then a waiter in the gap.

## Cause

`sendHeartbeat` updates the item's lookup time and lease only after the write
returns successfully.

## Fix

Before sending, `sendHeartbeat` calls `LockItem.shortenExpiryTo(sendTime +
newLease)`: if the new lease would end earlier than the item's current view, the
item takes the earlier end now. It never extends the item. If the write then
succeeds, the item takes the new lease as before. This matches the model's
`HeartbeatShrink = TRUE`, under which TLC finds no violation (51 million
states on `SmallFixed.cfg`).

## Upstream

Three lines in `sendHeartbeat` and a small method in `LockItem`, plus a JUnit 4
test with mocks: acquire, heartbeat with a long `leaseDurationToEnsure`, then a
default heartbeat whose `updateItem` throws `SdkClientException`; the item's
remaining lease must be at most the default lease.
