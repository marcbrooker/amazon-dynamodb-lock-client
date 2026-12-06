package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.Test;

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
}
