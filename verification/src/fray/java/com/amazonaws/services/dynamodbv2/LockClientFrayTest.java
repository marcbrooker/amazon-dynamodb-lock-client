package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;

import com.amazonaws.services.dynamodbv2.model.LockCurrentlyUnavailableException;
import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;

/**
 * Real threads on one lock client, under Fray's controlled scheduler. Fray explores thread interleavings (every
 * shared-memory access, monitor and park is a scheduling point) and reports any assertion or uncaught exception, in
 * any thread, with a replayable schedule.
 * <p>
 * Time comes from a manual clock so a run does not depend on real time; sleeping just yields.
 */
@Tag("fray")
@ExtendWith(FrayTestExtension.class)
class LockClientFrayTest {
    /** Time stands still unless a test moves it; sleep yields so other threads run. */
    static final class ManualClock implements LockClock {
        final AtomicLong now = new AtomicLong(1_000_000);

        @Override
        public long millisecondTime() {
            return this.now.get();
        }

        @Override
        public void sleep(final long milliseconds) throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            Thread.yield();
        }
    }

    private static AmazonDynamoDBLockClient client(final SimDynamoDb.Table table, final ManualClock clock, final String owner,
        final boolean background) {
        final AtomicInteger rvn = new AtomicInteger();
        return new AmazonDynamoDBLockClient(
            AmazonDynamoDBLockClientOptions.builder(new SimDynamoDb(table), table.name)
                .withOwnerName(owner)
                .withPartitionKeyName(LockSim.PK)
                .withLeaseDuration(1000L)
                .withHeartbeatPeriod(10L)
                .withTimeUnit(TimeUnit.MILLISECONDS)
                .withCreateHeartbeatBackgroundThread(background)
                .withClock(clock)
                .withRecordVersionNumberGenerator(() -> owner + "-" + rvn.getAndIncrement())
                .build());
    }

    private static void join(final Thread... threads) throws InterruptedException {
        for (final Thread t : threads) {
            t.join();
        }
    }

    /** A clock that reads a different time on each named thread; others read the default. */
    static final class ThreadClock implements LockClock {
        final java.util.concurrent.ConcurrentHashMap<String, Long> byThread = new java.util.concurrent.ConcurrentHashMap<>();
        volatile long otherwise;

        @Override
        public long millisecondTime() {
            return this.byThread.getOrDefault(Thread.currentThread().getName(), this.otherwise);
        }

        @Override
        public void sleep(final long milliseconds) throws InterruptedException {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            Thread.yield();
        }
    }

    /**
     * bugs/isexpired-torn-read.md (Specular D-12): a heartbeat that shortens the lease updates the lookup time and the
     * lease in two steps; a reader in between combines the new lookup time with the old, longer lease and sees a live
     * lock whose every consistent view is expired.
     * <p>
     * Times: lookup 1000, lease 650 (expiry 1650). The heartbeat, at 1500, asks for lease 100 (expiry 1600). The reader
     * reads at 1700: expired in the old view (1650), the shortened view (1600) and the new one (1600). Only the torn
     * view, lookup 1500 with the shortened lease 600 (expiry 2100), is live.
     */
    @FrayTest(iterations = 2000)
    void isExpiredNeverSeesHalfAnUpdate() throws Exception {
        final SimDynamoDb.Table table = new SimDynamoDb.Table(LockSim.TABLE, LockSim.PK, null);
        final ThreadClock clock = new ThreadClock();
        clock.otherwise = 1000;
        final AtomicInteger rvn = new AtomicInteger();
        final AmazonDynamoDBLockClient c = new AmazonDynamoDBLockClient(
            AmazonDynamoDBLockClientOptions.builder(new SimDynamoDb(table), table.name).withOwnerName("a")
                .withPartitionKeyName(LockSim.PK).withLeaseDuration(1000L).withHeartbeatPeriod(10L)
                .withTimeUnit(TimeUnit.MILLISECONDS).withCreateHeartbeatBackgroundThread(false).withClock(clock)
                .withRecordVersionNumberGenerator(() -> "a-" + rvn.getAndIncrement()).build());
        final LockItem item = c.acquireLock(AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS).build());
        c.sendHeartbeat(SendHeartbeatOptions.builder(item).withLeaseDurationToEnsure(650L).withTimeUnit(TimeUnit.MILLISECONDS).build());
        clock.byThread.put("heartbeater", 1500L);
        clock.byThread.put("reader", 1700L);
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        final boolean[] sawLive = {false};
        final Thread h = new Thread(() -> {
            try {
                c.sendHeartbeat(SendHeartbeatOptions.builder(item).withLeaseDurationToEnsure(100L)
                    .withTimeUnit(TimeUnit.MILLISECONDS).build());
            } catch (final Throwable t) {
                errors.add(t);
            }
        }, "heartbeater");
        final Thread r = new Thread(() -> sawLive[0] = !item.isExpired(), "reader");
        h.start();
        r.start();
        join(h, r);
        assertTrue(errors.isEmpty(), "heartbeat threw: " + errors);
        assertTrue(!sawLive[0], "isExpired() read the new lookup time with the old lease and reported a dead lock live");
        c.close();
    }

    /**
     * P9/P10: release racing the session monitor of the same lock, with the lock already in its danger zone. The
     * monitor thread must either fire the callback or be stopped; it must not die with an exception.
     */
    @FrayTest(iterations = 2000)
    void releaseRacesSessionMonitor() throws Exception {
        final SimDynamoDb.Table table = new SimDynamoDb.Table(LockSim.TABLE, LockSim.PK, null);
        final ManualClock clock = new ManualClock();
        final AmazonDynamoDBLockClient c = client(table, clock, "a", false);
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        final LockItem item = c.acquireLock(AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS)
            .withSessionMonitor(100L, Optional.of(() -> { })).build());
        clock.now.addAndGet(200); // into the danger zone: the monitor fires as soon as it runs
        final Thread releaser = new Thread(() -> {
            try {
                c.releaseLock(item);
            } catch (final Throwable t) {
                errors.add(t);
            }
        });
        releaser.start();
        join(releaser);
        assertTrue(errors.isEmpty(), "release threw: " + errors);
        assertTrue(item.isExpired());
        c.close();
    }

    /**
     * P1/P10: three threads on one client with a running heartbeat thread: two acquire the same key (one reentrant),
     * one releases whatever it can find. At the end at most one handle is live, and nothing threw an undocumented
     * exception.
     */
    @FrayTest(iterations = 2000)
    void concurrentAcquireReleaseAndHeartbeat() throws Exception {
        final SimDynamoDb.Table table = new SimDynamoDb.Table(LockSim.TABLE, LockSim.PK, null);
        final ManualClock clock = new ManualClock();
        final AmazonDynamoDBLockClient c = client(table, clock, "a", true);
        final List<LockItem> got = Collections.synchronizedList(new ArrayList<>());
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        final Runnable acquirer = () -> {
            try {
                got.add(c.acquireLock(AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS)
                    .withShouldSkipBlockingWait(true).withReentrant(got.isEmpty()).build()));
            } catch (final LockNotGrantedException | LockCurrentlyUnavailableException expected) {
                // lost the race
            } catch (final Throwable t) {
                errors.add(t);
            }
        };
        final Thread a = new Thread(acquirer);
        final Thread b = new Thread(acquirer);
        final Thread r = new Thread(() -> {
            try {
                final Optional<LockItem> l = c.getLock("k", Optional.empty());
                if (l.isPresent() && c.hasLock("k", Optional.empty())) {
                    c.releaseLock(l.get());
                }
            } catch (final Throwable t) {
                errors.add(t);
            }
        });
        a.start();
        b.start();
        r.start();
        join(a, b, r);
        assertTrue(errors.isEmpty(), "unexpected exception: " + errors);
        long live = got.stream().distinct().filter(i -> !i.isExpired()).count();
        assertTrue(live <= 1, "P1: " + live + " live handles for one key: " + got);
        c.close();
    }

    /**
     * P8/P10: a stale handle is released while the same key is acquired again on another thread. The newer handle,
     * if any, must still be heartbeated (in the client's map) unless it was itself released.
     */
    @FrayTest(iterations = 2000)
    void staleReleaseRacesReacquire() throws Exception {
        final SimDynamoDb.Table table = new SimDynamoDb.Table(LockSim.TABLE, LockSim.PK, null);
        final ManualClock clock = new ManualClock();
        final AmazonDynamoDBLockClient c = client(table, clock, "a", false);
        final List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());
        final LockItem first = c.acquireLock(AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS)
            .withDeleteLockOnRelease(false).build());
        c.releaseLock(first);
        final LockItem[] second = new LockItem[1];
        final Thread acquirer = new Thread(() -> {
            try {
                second[0] = c.acquireLock(AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS)
                    .withShouldSkipBlockingWait(true).build());
            } catch (final LockNotGrantedException | LockCurrentlyUnavailableException expected) {
                // fine
            } catch (final Throwable t) {
                errors.add(t);
            }
        });
        final Thread stale = new Thread(() -> {
            try {
                c.releaseLock(first);
                c.sendHeartbeat(first);
            } catch (final LockNotGrantedException expected) {
                // the stale handle is dead
            } catch (final Throwable t) {
                errors.add(t);
            }
        });
        acquirer.start();
        stale.start();
        join(acquirer, stale);
        assertTrue(errors.isEmpty(), "unexpected exception: " + errors);
        if (second[0] != null) {
            assertTrue(c.hasLock("k", Optional.empty()), "the newer handle was dropped by the stale one");
        }
        c.close();
    }
}
