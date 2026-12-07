package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Scripted scenarios on simulated time: a few lock clients on one {@link SimDynamoDb} table, driven by one test body
 * that runs as a world thread. Faults come only from {@link SimDynamoDb#script}, so a scenario is exact.
 */
final class SimHarness {
    static final long LEASE = 1000;
    static final long PERIOD = 200;

    final SimWorld world = new SimWorld(1);
    final SimDynamoDb.Table table = new SimDynamoDb.Table(LockSim.TABLE, LockSim.PK, null);
    final List<SimDynamoDb> connections = new ArrayList<>();
    final List<AmazonDynamoDBLockClient> clients = new ArrayList<>();
    private int rvn = 0;

    /** Creates a client with its own connection; background heartbeats on. Call from the scenario body. */
    AmazonDynamoDBLockClient client(final int maxAttempts) {
        return client(maxAttempts, true);
    }

    AmazonDynamoDBLockClient client(final int maxAttempts, final boolean backgroundHeartbeat) {
        return client(maxAttempts, backgroundHeartbeat, 1_000_000L * (this.clients.size() + 1));
    }

    /** A client whose clock starts at {@code offset} ms. */
    AmazonDynamoDBLockClient clientWithClockOffset(final int maxAttempts, final long offset) {
        return client(maxAttempts, true, offset);
    }

    AmazonDynamoDBLockClient client(final int maxAttempts, final boolean backgroundHeartbeat, final long clockOffset) {
        final int i = this.clients.size();
        final SimDynamoDb.Faults f = SimDynamoDb.Faults.calm();
        f.maxAttempts = maxAttempts;
        f.minLatency = 2;
        f.maxLatency = 2;
        f.attemptTimeout = 50;
        f.backoff = 0;
        final SimDynamoDb conn = new SimDynamoDb(this.world, this.table, "c" + i, f);
        final AmazonDynamoDBLockClient client = new AmazonDynamoDBLockClient(
            new AmazonDynamoDBLockClientOptions.AmazonDynamoDBLockClientOptionsBuilder(conn, LockSim.TABLE, "owner-c" + i,
                this.world.threadCreator())
                .withPartitionKeyName(LockSim.PK)
                .withLeaseDuration(LEASE)
                .withHeartbeatPeriod(PERIOD)
                .withTimeUnit(TimeUnit.MILLISECONDS)
                .withCreateHeartbeatBackgroundThread(backgroundHeartbeat)
                .withClock(new SimClock(this.world, clockOffset, 1.0))
                .withRecordVersionNumberGenerator(() -> "c" + i + "-" + (this.rvn++))
                .build());
        this.connections.add(conn);
        this.clients.add(client);
        return client;
    }

    SimDynamoDb connection(final int i) {
        return this.connections.get(i);
    }

    void sleep(final long ms) {
        try {
            this.world.sleep(ms);
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    static AcquireLockOptions.AcquireLockOptionsBuilder options(final String key) {
        return AcquireLockOptions.builder(key).withTimeUnit(TimeUnit.MILLISECONDS).withRefreshPeriod(100L)
            .withAdditionalTimeToWaitForLock(0L);
    }

    /** Runs {@code body} on a world thread and fails the test if it, or anything in the world, failed. */
    static void run(final Consumer<SimHarness> body) {
        final SimHarness h = new SimHarness();
        try {
            h.world.run(() -> body.accept(h), 600_000, () -> { });
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        }
        final Throwable t = h.world.failure();
        if (t != null) {
            System.err.println("---- trace ----\n" + h.world.recentTrace());
            if (t instanceof AssertionError && t.getCause() instanceof AssertionError
                && t.getMessage().startsWith("uncaught exception in setup")) {
                throw (AssertionError) t.getCause();
            }
            fail(t);
        }
    }
}
