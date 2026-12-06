# A retried acquire or heartbeat reports a lost lock that the client actually holds

**Severity:** Medium (a held lock is given up and sits unused for a lease; no second holder)
**Properties:** P5 (a heartbeated lock is kept), P7 (a free lock is acquired)
**Status:** fixed on this fork

## What happens

Every write the client makes is conditional, and the AWS SDK retries a call
whose response is lost (socket or attempt timeout) or that gets a retryable
error after being applied (HTTP 500). When the first attempt was applied, the
retry fails its condition:

- **Heartbeat.** The first attempt set a new record version number (RVN). The
  retry still conditions on the old RVN, fails, and `sendHeartbeat` concludes
  "Someone else acquired the lock". It stops heartbeating, stops the session
  monitor and throws `LockNotGrantedException`. DynamoDB says this client holds
  the lock, with a fresh RVN that nobody refreshes, so no one can use the lock
  for a full lease.
- **Acquire of a free, released or expired lock.** The first attempt wrote the
  lock. The retry fails, and `acquireLock` throws `LockNotGrantedException`
  ("someone else acquired it") or, with time left, polls again and then waits
  out its own lock's lease before stealing it from itself.

This is the same class of bug as
[marcbrooker/lease-client#2](https://github.com/marcbrooker/lease-client/issues/2).

## Reproduction

- `verification/.../BugScenarioTest#aRetriedHeartbeatThatAlreadyAppliedKeepsTheLock`
- `verification/.../BugScenarioTest#aRetriedAcquireThatAlreadyAppliedGetsTheLock`
- `src/test/.../AmazonDynamoDBLockClientTest#sendHeartbeat_whenRetryFailsConditionButFirstAttemptApplied_keepsLock`
  (JUnit 4, mocks)

The random simulation's lossy mode hits this often (`heartbeatsLost` and
`acquireFailed` counts), but P1 does not catch it, because the result is a
lock with no holder, not two holders. It was found by reading the write paths
against the SDK's retry behavior, then written as the scenarios above.

## Cause

`putLockItemAndStartSessionMonitor`, `updateItemAndStartSessionMonitor` and
`sendHeartbeat` treat every `ConditionalCheckFailedException` as "another
client wrote the item". With SDK retries that is not true.

## Fix

On `ConditionalCheckFailedException` from these three writes, the client reads
the item with a consistent read (`writtenByThisRequest`). Record version numbers
are unique per write, so if the item carries the RVN this request wrote, with
this client's owner name and no `isReleased`, then an earlier attempt of this
request was applied and nobody has written since. The client then treats the
write as a success. Otherwise, or if the read fails, it behaves as before.

The extra read happens only on the condition-failed path. Over the same 300
lossy seeds, failed heartbeats went from 418 to 223 and `releaseLock` returning
`false` from 549 to 309.

The lease start is still the time before the first attempt was sent, which is
earlier than the write, so the client's view of its own lease stays
conservative.

## Upstream

Change to `AmazonDynamoDBLockClient.java` (one helper, three call sites) plus the
JUnit 4 test. The integration tests (`-Pintegration-tests`, DynamoDB Local)
pass with the change.
