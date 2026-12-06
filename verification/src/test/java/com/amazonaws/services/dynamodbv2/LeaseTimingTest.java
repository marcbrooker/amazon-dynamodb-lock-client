package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * The lease timing rule behind P1, as exact scenarios: a holder counts its lease from just before it sends the
 * write; a waiter counts from just after it reads. A write whose answer is slow must not stretch the holder's lease.
 * The random simulation hits these only now and then; these tests pin them down (they catch the
 * "...-lease-starts-after-write" mutants in scripts/sim_mutants.py every time).
 */
class LeaseTimingTest {
    private static final long SLOW = SimHarness.LEASE * 6 / 10;

    private static LockItem acquire(final AmazonDynamoDBLockClient c, final AcquireLockOptions o) {
        try {
            return c.acquireLock(o);
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** c0 gets the lock with a slow answer and then goes silent; c1 waits it out. They must not overlap. */
    private static void slowAcquireThenTakeover(final boolean updateForm) {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final AmazonDynamoDBLockClient c1 = h.client(1, false);
            if (updateForm) {
                // The update form needs an existing record: make a released one.
                final LockItem setup = acquire(c1, SimHarness.options("k").withDeleteLockOnRelease(false).build());
                c1.releaseLock(ReleaseLockOptions.builder(setup).withDeleteLock(false).build());
            }
            h.connection(0).faults.slowResponse = SLOW;
            h.connection(0).script(SimDynamoDb.Fault.NONE, SimDynamoDb.Fault.SLOW_RESPONSE); // the read, then the write
            final LockItem held = acquire(c0, SimHarness.options("k").withUpdateExistingLockRecord(updateForm).build());
            final LockItem taken = acquire(c1, SimHarness.options("k")
                .withAdditionalTimeToWaitForLock(3 * SimHarness.LEASE).build());
            assertTrue(!taken.isExpired());
            assertTrue(held.isExpired(), "P1: the slow acquire's handle is still live when another client takes the lock");
        });
    }

    @Test
    void aSlowPutDoesNotStretchTheLease() {
        slowAcquireThenTakeover(false);
    }

    @Test
    void aSlowUpdateDoesNotStretchTheLease() {
        slowAcquireThenTakeover(true);
    }

    /** The same for a heartbeat: its slow answer must not move the lease start past the moment it was sent. */
    @Test
    void aSlowHeartbeatDoesNotStretchTheLease() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final AmazonDynamoDBLockClient c1 = h.client(1, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            h.connection(0).faults.slowResponse = SLOW;
            h.connection(0).script(SimDynamoDb.Fault.SLOW_RESPONSE);
            c0.sendHeartbeat(SendHeartbeatOptions.builder(held).withLeaseDurationToEnsure(SimHarness.LEASE)
                .withTimeUnit(TimeUnit.MILLISECONDS).build());
            final LockItem taken = acquire(c1, SimHarness.options("k")
                .withAdditionalTimeToWaitForLock(3 * SimHarness.LEASE).build());
            assertTrue(!taken.isExpired());
            assertTrue(held.isExpired(), "P1: the slow heartbeat's handle is still live when another client takes the lock");
        });
    }
}
