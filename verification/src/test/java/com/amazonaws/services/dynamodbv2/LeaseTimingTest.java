package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

/**
 * The lease timing rule behind P1, as exact scenarios: a holder counts its lease from just before it sends the
 * write; a waiter counts from just after it reads. A write whose answer is slow must not stretch the holder's lease.
 * The random simulation hits these only now and then; these tests pin them down (they catch the
 * "...-lease-starts-after-write" mutants in scripts/sim_mutants.py every time).
 * <p>
 * In each test c0 writes with a slow answer and then goes silent, while c1, started just after the write is applied,
 * reads c0's record and waits it out. When c1 gets the lock, c0's handle must already be expired.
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

    /**
     * @param slowWrite c0's write, given c0; its connection's next attempts are scripted by the caller
     */
    private static void takeoverDuringSlowAnswer(final SimHarness h, final AmazonDynamoDBLockClient c0,
        final AmazonDynamoDBLockClient c1, final Function<AmazonDynamoDBLockClient, LockItem> slowWrite) {
        final LockItem[] taken = new LockItem[1];
        final boolean[] done = {false};
        h.world.startActor("waiter", () -> {
            h.sleep(20); // after c0's write is applied (2 ms each way), well before its answer
            taken[0] = acquire(c1, SimHarness.options("k").withAdditionalTimeToWaitForLock(3 * SimHarness.LEASE).build());
            done[0] = true;
        });
        final LockItem held = slowWrite.apply(c0);
        while (!done[0]) {
            h.sleep(10);
            assertTrue(!done[0] || held.isExpired(),
                "P1: c0's handle is still live when c1 takes the lock; c0's lease started after its write");
        }
        assertTrue(!taken[0].isExpired());
    }

    private static void slowAcquire(final boolean updateForm) {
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
            takeoverDuringSlowAnswer(h, c0, c1,
                c -> acquire(c, SimHarness.options("k").withUpdateExistingLockRecord(updateForm).build()));
        });
    }

    @Test
    void aSlowPutDoesNotStretchTheLease() {
        slowAcquire(false);
    }

    @Test
    void aSlowUpdateDoesNotStretchTheLease() {
        slowAcquire(true);
    }

    @Test
    void aSlowHeartbeatDoesNotStretchTheLease() {
        SimHarness.run(h -> {
            final AmazonDynamoDBLockClient c0 = h.client(1, false);
            final AmazonDynamoDBLockClient c1 = h.client(1, false);
            final LockItem held = acquire(c0, SimHarness.options("k").build());
            h.connection(0).faults.slowResponse = SLOW;
            h.connection(0).script(SimDynamoDb.Fault.SLOW_RESPONSE);
            takeoverDuringSlowAnswer(h, c0, c1, c -> {
                c.sendHeartbeat(SendHeartbeatOptions.builder(held).withLeaseDurationToEnsure(SimHarness.LEASE)
                    .withTimeUnit(TimeUnit.MILLISECONDS).build());
                return held;
            });
        });
    }
}
