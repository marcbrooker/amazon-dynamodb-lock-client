package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.awscore.exception.AwsServiceException;

import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;

/**
 * Exact scenarios for the bugs in {@code bugs/}, on simulated time. Each one failed before its fix.
 */
class BugScenarioTest {

    private static LockItem acquire(final AmazonDynamoDBLockClient c, final AcquireLockOptions o) {
        try {
            return c.acquireLock(o);
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static Optional<LockItem> tryAcquire(final AmazonDynamoDBLockClient c, final AcquireLockOptions o) {
        try {
            return c.tryAcquireLock(o);
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** bugs/stale-handle-drops-newer-lock.md: releasing an old handle must not stop heartbeats for a newer one. */
    @Test
    void releasingAStaleHandleKeepsTheNewerLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final AmazonDynamoDBLockClient c1 = h.client(1);
            final LockItem first = acquire(c0, SimHarness.options("k").withDeleteLockOnRelease(false).build());
            assertTrue(c0.releaseLock(first));
            final LockItem second = acquire(c0, SimHarness.options("k").build());
            assertFalse(c0.releaseLock(first), "the stale handle no longer holds the lock");
            h.sleep(3 * SimHarness.LEASE);
            assertFalse(second.isExpired(), "the newer lock stopped being heartbeated");
            assertFalse(tryAcquire(c1, SimHarness.options("k").withAdditionalTimeToWaitForLock(SimHarness.LEASE).build()).isPresent(),
                "another client took the newer lock");
        });
    }

    /**
     * bugs/retried-write-reports-lost-lock.md: a heartbeat applied by its first attempt, whose response was lost, is
     * retried by the SDK; the retry fails its condition (the rvn already changed) and the client drops a lock it holds.
     */
    @Test
    void aRetriedHeartbeatThatAlreadyAppliedKeepsTheLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(2, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            h.connection(0).script(SimDynamoDb.Fault.DROP_RESPONSE, SimDynamoDb.Fault.NONE);
            c0.sendHeartbeat(held);
            assertFalse(held.isExpired());
            assertTrue(c0.hasLock("k", Optional.empty()), "the client dropped a lock that DynamoDB says it holds");
        });
    }

    /** bugs/retried-write-reports-lost-lock.md: the same for the put that acquires a free lock. */
    @Test
    void aRetriedAcquireThatAlreadyAppliedGetsTheLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(2);
            h.connection(0).script(SimDynamoDb.Fault.NONE, SimDynamoDb.Fault.DROP_RESPONSE, SimDynamoDb.Fault.NONE);
            final Optional<LockItem> got = tryAcquire(c0, SimHarness.options("k").build());
            assertTrue(got.isPresent(), "acquire failed although its write took the lock");
        });
    }

    /**
     * bugs/update-acquire-keeps-old-data.md: acquiring with updateExistingLockRecord and no data (replaceData is on by
     * default) must clear the previous owner's data, as the PutItem form does.
     */
    @Test
    void anUpdateAcquireWithoutDataClearsTheOldData() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final AmazonDynamoDBLockClient c1 = h.client(1);
            final LockItem first = acquire(c0, SimHarness.options("k").withDeleteLockOnRelease(false)
                .withData(java.nio.ByteBuffer.wrap("old".getBytes(java.nio.charset.StandardCharsets.UTF_8))).build());
            assertTrue(c0.releaseLock(ReleaseLockOptions.builder(first).withDeleteLock(false).build()));
            final LockItem second = acquire(c1, SimHarness.options("k").withUpdateExistingLockRecord(true).build());
            assertFalse(second.getData().isPresent(), "replaceData with no data gives a handle without data");
            assertFalse(h.table.get(h.table.id(java.util.Collections.singletonMap(LockSim.PK,
                software.amazon.awssdk.services.dynamodb.model.AttributeValue.builder().s("k").build()))).containsKey("data"),
                "the record still carries the previous owner's data, which the next acquirer will read");
        });
    }

    /**
     * bugs/shorter-heartbeat-lease-overlap.md (found by TLC): the holder extends its lease, then a normal heartbeat
     * stores the shorter default lease but its answer is lost. A waiter that read the new record waits only the short
     * lease; the holder still trusts the long one.
     */
    @Test
    void aHeartbeatThatShortensTheLeaseShortensTheHandleFirst() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final AmazonDynamoDBLockClient c1 = h.client(1, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            c0.sendHeartbeat(SendHeartbeatOptions.builder(held).withLeaseDurationToEnsure(3 * SimHarness.LEASE)
                .withTimeUnit(java.util.concurrent.TimeUnit.MILLISECONDS).build());
            h.connection(0).script(SimDynamoDb.Fault.DROP_RESPONSE);
            assertThrows(software.amazon.awssdk.core.exception.SdkClientException.class, () -> c0.sendHeartbeat(held));
            final LockItem taken = acquire(c1, SimHarness.options("k").withAdditionalTimeToWaitForLock(3 * SimHarness.LEASE).build());
            assertFalse(taken.isExpired());
            assertTrue(held.isExpired(), "P1: two live handles; the holder still trusts the longer lease");
        });
    }

    /**
     * bugs/release-returns-false-after-retried-delete.md: a delete-release whose first attempt was applied and whose
     * response was lost must still report success.
     */
    @Test
    void aRetriedReleaseThatAlreadyDeletedReturnsTrue() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(2);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            // Old client: one delete (applied, answer lost), retried. New client: update (lost answer, retried), delete.
            h.connection(0).script(SimDynamoDb.Fault.DROP_RESPONSE, SimDynamoDb.Fault.NONE,
                SimDynamoDb.Fault.DROP_RESPONSE, SimDynamoDb.Fault.NONE);
            assertTrue(c0.releaseLock(ReleaseLockOptions.builder(held).withDeleteLock(true).build()),
                "releaseLock said someone else had the lock, but it released it");
        });
    }

    /**
     * bugs/failed-heartbeat-applied-drops-lock.md (Specular D-4, found by P15): a heartbeat is applied but every
     * answer is lost, so the call fails; the next heartbeat's condition names the old RVN and fails. The client must
     * recognize its own earlier write and keep the lock.
     */
    @Test
    void aHeartbeatAppliedWithLostAnswersDoesNotDropTheLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            h.connection(0).script(SimDynamoDb.Fault.DROP_RESPONSE);
            assertThrows(software.amazon.awssdk.core.exception.SdkClientException.class, () -> c0.sendHeartbeat(held));
            c0.sendHeartbeat(held);
            assertTrue(c0.hasLock("k", Optional.empty()), "the client dropped a lock it still holds");
            assertFalse(held.isExpired());
        });
    }

    /**
     * bugs/heartbeat-precheck-race.md (Specular D-3): a slow heartbeat is in flight when its lease runs out; another
     * thread's sendHeartbeat sees the item expired and drops it; the slow heartbeat then succeeds. The live item must
     * still be tracked.
     */
    @Test
    void aHeartbeatThatLandsAfterAnotherThreadGaveUpKeepsTheLockTracked() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            // Heartbeat at 0.6 lease; its answer comes 0.5 lease later, after the old lease ran out but well inside
            // the new one.
            h.sleep(SimHarness.LEASE * 6 / 10);
            h.connection(0).faults.slowResponse = SimHarness.LEASE / 2;
            h.connection(0).script(SimDynamoDb.Fault.SLOW_RESPONSE);
            final boolean[] done = {false};
            h.world.startActor("slow-heartbeat", () -> {
                c0.sendHeartbeat(held);
                done[0] = true;
            });
            h.sleep(SimHarness.LEASE * 45 / 100); // the old lease has run out; the heartbeat's answer has not come
            try {
                c0.sendHeartbeat(held); // before the fix: throws at once; after: waits for the slow one, then succeeds
            } catch (final LockNotGrantedException expectedBeforeTheFix) {
                // fine either way; the check is below
            }
            while (!done[0]) {
                h.sleep(10);
            }
            assertTrue(held.isExpired() || c0.hasLock("k", Optional.empty()),
                "the item is live again but its client no longer tracks or heartbeats it");
        });
    }

    /**
     * bugs/late-acquire-replaces-newer-lock.md (Specular D-1): thread A's acquire is applied but answered late; thread B
     * of the same client waits out A's lease and takes the lock; then A's answer arrives. B's handle must stay tracked.
     */
    @Test
    void aLateAcquireAnswerDoesNotReplaceANewerAcquisition() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            h.connection(0).faults.slowResponse = 4 * SimHarness.LEASE;
            h.connection(0).script(SimDynamoDb.Fault.NONE, SimDynamoDb.Fault.SLOW_RESPONSE); // A's read, A's put
            final LockItem[] a = new LockItem[1];
            final boolean[] aDone = {false};
            h.world.startActor("A", () -> {
                try {
                    a[0] = acquire(c0, SimHarness.options("k").build());
                } catch (final LockNotGrantedException expectedAfterTheFix) {
                    // A's lock was taken before A heard it had it
                }
                aDone[0] = true;
            });
            h.sleep(50); // A's put is applied
            final LockItem b = acquire(c0, SimHarness.options("k").withAdditionalTimeToWaitForLock(2 * SimHarness.LEASE).build());
            while (!aDone[0]) {
                h.sleep(10);
            }
            assertFalse(b.isExpired());
            assertTrue(SimInternals.heldLock(c0, b.getUniqueIdentifier()) == b,
                "A's late answer replaced B's live lock in the client: B is no longer heartbeated");
            assertTrue(a[0] == null || a[0].isExpired(), "A's handle is live although B holds the lock");
        });
    }

    /** bugs/besteffort-release-throws.md (Specular D-15): bestEffort ignores service errors too, as documented. */
    @Test
    void aBestEffortReleaseIgnoresServiceErrors() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            for (final SimDynamoDb.Fault f : new SimDynamoDb.Fault[] {SimDynamoDb.Fault.THROTTLE, SimDynamoDb.Fault.E500_BEFORE,
                SimDynamoDb.Fault.E503}) {
                final LockItem held = acquire(c0, SimHarness.options("k").build());
                h.connection(0).script(f);
                assertTrue(c0.releaseLock(ReleaseLockOptions.builder(held).withBestEffort(true).build()),
                    "a bestEffort release threw on " + f);
                h.sleep(2 * SimHarness.LEASE); // let the unreleased lock expire
            }
        });
    }

    /**
     * bugs/session-monitor-misses-short-lease.md (Specular D-10): after a heartbeat shortens the lease below the monitor's
     * safe time, the lock must not run out without its danger-zone callback.
     */
    @Test
    void aLeaseShortenedBelowTheSafeTimeStillWarns() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final int[] fired = {0};
            final LockItem held = acquire(c0, SimHarness.options("k")
                .withSessionMonitor(SimHarness.LEASE * 8 / 10, Optional.of(() -> fired[0]++)).build());
            c0.sendHeartbeat(SendHeartbeatOptions.builder(held).withLeaseDurationToEnsure(SimHarness.LEASE * 3 / 10)
                .withTimeUnit(java.util.concurrent.TimeUnit.MILLISECONDS).build()); // a heartbeat with a short lease
            assertEquals(SimHarness.LEASE * 3 / 10, held.getLeaseDuration());
            h.sleep(SimHarness.LEASE * 4 / 10); // no more heartbeats: the short lease runs out
            assertTrue(held.isExpired());
            assertEquals(1, fired[0], "the lock was lost without a danger-zone callback");
        });
    }

    /**
     * bugs/second-release-rewrites-data.md (Specular D-14): releasing an already released handle again, with new data,
     * must not change the released lock's data under a consistent acquirer, which then inherits the wrong data.
     */
    @Test
    void releasingAReleasedHandleAgainDoesNotChangeItsData() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final AmazonDynamoDBLockClient c1 = h.client(2);
            final LockItem first = acquire(c0, SimHarness.options("k").withDeleteLockOnRelease(false).build());
            assertTrue(c0.releaseLock(ReleaseLockOptions.builder(first).withDeleteLock(false)
                .withData(java.nio.ByteBuffer.wrap("d1".getBytes(java.nio.charset.StandardCharsets.UTF_8))).build()));
            // c1 reads (sees d1); its write is lost once and resent, landing after c0's second release.
            h.connection(1).script(SimDynamoDb.Fault.NONE, SimDynamoDb.Fault.DROP_REQUEST, SimDynamoDb.Fault.NONE);
            final LockItem[] got = new LockItem[1];
            final boolean[] done = {false};
            h.world.startActor("c1", () -> {
                got[0] = acquire(c1, SimHarness.options("k").withReplaceData(false).withAcquireReleasedLocksConsistently(true)
                    .build());
                done[0] = true;
            });
            h.sleep(10);
            final boolean again = c0.releaseLock(ReleaseLockOptions.builder(first).withDeleteLock(false)
                .withData(java.nio.ByteBuffer.wrap("d2".getBytes(java.nio.charset.StandardCharsets.UTF_8))).build());
            while (!done[0]) {
                h.sleep(5);
            }
            final String expected = again ? "d2" : "d1"; // the data of the last release that said it took effect
            final String inherited = java.nio.charset.StandardCharsets.UTF_8.decode(got[0].getData().get().duplicate()).toString();
            assertEquals(expected, inherited, "the second release returned " + again + " but c1 inherited " + inherited);
        });
    }

    /** bugs/close-races.md (Specular D-6): an acquire that finishes during close() must not leave a held lock. */
    @Test
    void anAcquireThatFinishesDuringCloseDoesNotLeaveAHeldLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            h.connection(0).faults.slowResponse = 300;
            h.connection(0).script(SimDynamoDb.Fault.NONE, SimDynamoDb.Fault.SLOW_RESPONSE); // the read, then a slow put
            final LockItem[] got = new LockItem[1];
            final boolean[] done = {false};
            h.world.startActor("acquirer", () -> {
                try {
                    got[0] = acquire(c0, SimHarness.options("k").build());
                } catch (final LockNotGrantedException expectedAfterTheFix) {
                    // the client was closed
                }
                done[0] = true;
            });
            h.sleep(100); // the put is applied; its answer has not come
            try {
                c0.close();
            } catch (final java.io.IOException e) {
                throw new AssertionError(e);
            }
            while (!done[0]) {
                h.sleep(5);
            }
            assertTrue(got[0] == null || got[0].isExpired(),
                "a lock acquired during close() is live, but nothing heartbeats it");
            assertFalse(c0.hasLock("k", Optional.empty()));
        });
    }

    /** bugs/close-races.md (Specular D-7): close() must stop session monitors even if a release fails. */
    @Test
    void closeStopsSessionMonitorsWhenAReleaseFails() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            acquire(c0, SimHarness.options("k").withSessionMonitor(SimHarness.LEASE / 2, Optional.of(() -> { })).build());
            assertEquals(1, SimInternals.monitorCount(c0));
            h.connection(0).script(SimDynamoDb.Fault.DROP_REQUEST); // the release fails
            try {
                c0.close();
            } catch (final java.io.IOException e) {
                throw new AssertionError(e);
            }
            assertEquals(0, SimInternals.monitorCount(c0), "a session monitor still runs after close()");
        });
    }

    /** bugs/close-races.md (Specular D-8): close() must not return while the heartbeat thread still runs. */
    @Test
    void closeWaitsForTheHeartbeatThreadEvenIfInterrupted() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            acquire(c0, SimHarness.options("k").build());
            h.connection(0).faults.slowResponse = 300;
            h.sleep(SimHarness.PERIOD - 10);
            h.connection(0).script(SimDynamoDb.Fault.SLOW_RESPONSE, SimDynamoDb.Fault.SLOW_RESPONSE); // heartbeat, release
            final Thread closer = h.world.startActor("closer", () -> {
                try {
                    c0.close();
                } catch (final java.io.IOException e) {
                    throw new AssertionError(e);
                }
                assertFalse(SimInternals.heartbeatThreadAlive(c0), "close() returned while the heartbeat thread runs");
            });
            h.sleep(400); // the release answered; close() now waits for the heartbeat thread's slow heartbeat
            closer.interrupt();
            h.sleep(SimHarness.LEASE);
        });
    }

    /** bugs/getlock-view-looks-held.md (Specular D-11): a getLock view must not look held when the clock is small. */
    @Test
    void aGetLockViewIsExpiredEvenWithASmallClock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final AmazonDynamoDBLockClient c1 = h.clientWithClockOffset(1, 0);
            acquire(c0, SimHarness.options("k").build());
            final Optional<LockItem> view = c1.getLock("k", Optional.empty());
            assertTrue(view.isPresent());
            // c1's clock reads near 0, as System.nanoTime() may (its origin is arbitrary).
            assertTrue(view.get().isExpired(), "a view of another client's lock reports isExpired() == false");
        });
    }

    /** bugs/stale-handle-drops-newer-lock.md: the same through sendHeartbeat on the old handle. */
    @Test
    void heartbeatingAStaleHandleKeepsTheNewerLock() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final LockItem first = acquire(c0, SimHarness.options("k").build());
            assertTrue(c0.releaseLock(first));
            final LockItem second = acquire(c0, SimHarness.options("k").build());
            assertThrows(LockNotGrantedException.class, () -> c0.sendHeartbeat(first));
            h.sleep(3 * SimHarness.LEASE);
            assertFalse(second.isExpired(), "the newer lock stopped being heartbeated");
        });
    }

    /** bugs/stale-handle-drops-newer-lock.md: and the newer lock's session monitor must keep running. */
    @Test
    void releasingAStaleHandleKeepsTheNewerSessionMonitor() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final LockItem first = acquire(c0, SimHarness.options("k").withDeleteLockOnRelease(false).build());
            assertTrue(c0.releaseLock(first));
            final boolean[] fired = {false};
            final LockItem second = acquire(c0, SimHarness.options("k")
                .withSessionMonitor(SimHarness.LEASE / 2, Optional.of(() -> fired[0] = true)).build());
            assertThrows(LockNotGrantedException.class, () -> c0.sendHeartbeat(first));
            // No heartbeats (background thread off), so the newer lock enters its danger zone.
            h.sleep(SimHarness.LEASE);
            assertTrue(second.amIAboutToExpire());
            h.sleep(10);
            // The callback runs on a platform thread; give it real time.
            for (int i = 0; i < 200 && !fired[0]; i++) {
                try {
                    Thread.sleep(5);
                } catch (final InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            assertTrue(fired[0], "the newer lock's session monitor was killed by an operation on the stale handle");
        });
    }

    /**
     * bugs/failed-release-leaves-handle-live.md: the release was applied but the call failed. The handle must not stay
     * live, because another client can take the lock at once.
     */
    @Test
    void aReleaseThatFailsAfterItWasAppliedExpiresTheHandle() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1);
            final AmazonDynamoDBLockClient c1 = h.client(1);
            final LockItem held = acquire(c0, SimHarness.options("k").withDeleteLockOnRelease(false).build());
            h.connection(0).script(SimDynamoDb.Fault.E500_AFTER);
            assertThrows(AwsServiceException.class,
                () -> c0.releaseLock(ReleaseLockOptions.builder(held).withDeleteLock(false).build()));
            final Optional<LockItem> other = tryAcquire(c1, SimHarness.options("k").build());
            assertTrue(other.isPresent(), "the release took effect, so the lock is free");
            assertTrue(held.isExpired(), "two live handles: the failed release left the old one live");
        });
    }

    /**
     * bugs/failed-release-leaves-handle-live.md: a delete whose response was lost is retried by the SDK; the retry
     * fails its condition because the item is gone, and releaseLock returns false although it released the lock.
     */
    @Test
    void aRetriedDeleteThatAlreadyReleasedExpiresTheHandle() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(2);
            final AmazonDynamoDBLockClient c1 = h.client(1);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            h.connection(0).script(SimDynamoDb.Fault.DROP_RESPONSE, SimDynamoDb.Fault.NONE);
            c0.releaseLock(ReleaseLockOptions.builder(held).withDeleteLock(true).build());
            final Optional<LockItem> other = tryAcquire(c1, SimHarness.options("k").build());
            assertTrue(other.isPresent(), "the first attempt deleted the lock, so it is free");
            assertTrue(held.isExpired(), "two live handles: the retried delete left the old one live");
        });
    }
}
