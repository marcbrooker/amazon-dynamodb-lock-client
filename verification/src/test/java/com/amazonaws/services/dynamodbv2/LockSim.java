package com.amazonaws.services.dynamodbv2;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import com.amazonaws.services.dynamodbv2.model.LockCurrentlyUnavailableException;
import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;

/**
 * Runs real {@link AmazonDynamoDBLockClient}s against a {@link SimDynamoDb} table in a {@link SimWorld}, and checks
 * the properties in {@code docs/spec.md} after every step.
 * <p>
 * Each client has its own clock and its own faulty connection. Actor threads acquire, hold, heartbeat and release
 * locks with randomly chosen options, and sometimes keep a stale handle and use it later, or cut their client off from
 * the table for good (a crash, as far as everyone else can tell).
 */
final class LockSim {
    static final String TABLE = "locks";
    static final String PK = "key";
    static final String SK = "sortKey";

    /** The kind of run. Each mode turns on the properties that should hold in it. */
    enum Mode {
        /** No faults, short latency, equal clock rates: every property including "a heartbeated lock is kept". */
        CALM,
        /** Lost requests and responses, throttling, 500s and 503s, SDK retries, slow calls, crashes. */
        LOSSY,
        /** As CALM plus crashes, but clock rates differ by up to {@code drift}: breaks assumption A2. */
        DRIFT,
    }

    static final class Config {
        Mode mode = Mode.CALM;
        int clients = 3;
        int actorsPerClient = 1;
        int keys = 1;
        boolean sortKey = false;
        boolean backgroundHeartbeat = true;
        long lease = 2000;
        long heartbeatPeriod = 400;
        long duration = 30_000;
        double drift = 0.0;
        boolean staleHandles = true;
        boolean sessionMonitors = true;
        double crashChance = 0.0;
        /** All clients use one owner name, as when users set it to a shared hostname. Breaks A3 on purpose. */
        boolean sharedOwnerName = false;
        /** Index of a client that some thread closes during the run, or -1. */
        int closeClient = -1;
        /** maxLockObservationCacheSize, or 0 for the default. */
        int observationCache = 0;
        /** Clock offsets near zero, as System.nanoTime() can be (its origin is arbitrary). */
        boolean smallClockOffsets = false;

        @Override
        public String toString() {
            return "mode=" + mode + " clients=" + clients + " actorsPerClient=" + actorsPerClient + " keys=" + keys + " sortKey="
                + sortKey + " backgroundHeartbeat=" + backgroundHeartbeat + " lease=" + lease + " period=" + heartbeatPeriod
                + " duration=" + duration + " drift=" + drift + " staleHandles=" + staleHandles + " sessionMonitors="
                + sessionMonitors + " crashChance=" + crashChance + " sharedOwnerName=" + sharedOwnerName + " closeClient=" + closeClient
                + " observationCache=" + observationCache + " smallClockOffsets=" + smallClockOffsets;
        }
    }

    /** Statistics from one run, for coverage checks. */
    static final class Stats {
        long acquired;
        long released;
        long releaseFalse;
        long releaseThrew;
        /** P3 violations (known bug, report-only by default). */
        long releaseFalseButApplied;
        /** releaseLock returned false after its write applied and another client then took the lock (ambiguous). */
        long releaseFalseRaced;
        /** Acquires with acquireReleasedLocksConsistently = false that kept older data than the lock had (documented). */
        long staleDataInherited;
        long acquireFailed;
        /** Acquisitions that waited at least a lease: taking over a lock nobody released. */
        long steals;
        long heartbeatsLost;
        long staleOps;
        long crashes;
        long callbacks;
        long maxLive;
        long traceHash;
        Throwable failure;
        String trace;
        String fullTrace;
        java.util.List<java.nio.file.Path> tlaTraces = java.util.Collections.emptyList();

        @Override
        public String toString() {
            return "acquired=" + acquired + " released=" + released + " releaseFalse=" + releaseFalse + " releaseThrew="
                + releaseThrew + " releaseFalseButApplied=" + releaseFalseButApplied + " releaseFalseRaced=" + releaseFalseRaced + " staleDataInherited=" + staleDataInherited
                + " acquireFailed=" + acquireFailed + " steals=" + steals + " heartbeatsLost=" + heartbeatsLost
                + " staleOps=" + staleOps + " crashes=" + crashes + " callbacks=" + callbacks;
        }
    }

    /** A handle returned by acquireLock, as the oracle tracks it. */
    private static final class Held {
        final int client;
        final LockItem item;
        final String key;
        final long acquiredAt;
        /* The RVN the acquire wrote: the start of this acquisition's RVN chain in the table. */
        final String acquireRvn;
        boolean releaseCalled;
        /* Session monitor: safe time (or -1 if none), callbacks fired, and how releaseLock ended (null: not called). */
        long monitorSafe = -1;
        int callbacks;
        String releaseResult;

        /* Records how a release ended; one that returned (true or false) stays the result if the handle is released again. */
        void setRelease(final String result) {
            if (this.releaseResult == null || "threw".equals(this.releaseResult)) {
                this.releaseResult = result;
            }
        }

        Held(final int client, final LockItem item, final String key, final long acquiredAt) {
            this.client = client;
            this.item = item;
            this.key = key;
            this.acquiredAt = acquiredAt;
            this.acquireRvn = item.getRecordVersionNumber();
        }

        @Override
        public String toString() {
            return "c" + client + ":" + key + "@" + acquiredAt + "[rvn=" + item.getRecordVersionNumber() + " lookup="
                + item.getLookupTime() + " lease=" + item.getLeaseDuration() + "]";
        }
    }

    private final SimWorld world;
    private final Config config;
    private final SimDynamoDb.Table table;
    private final List<AmazonDynamoDBLockClient> clients = new ArrayList<>();
    private final List<SimDynamoDb> connections = new ArrayList<>();
    private final List<SimClock> clocks = new ArrayList<>();
    private final boolean[] crashed;
    /* close() was called on the client (closing) or has returned (closed). */
    private final boolean[] closing;
    private final boolean[] closed;
    /* Acquires in progress per client: an acquire that lands during close() cleans up after itself, before it returns. */
    private final int[] acquiring;
    private final List<Held> held = new ArrayList<>();
    private final Map<LockItem, Held> byItem = new IdentityHashMap<>();
    private final Stats stats = new Stats();
    private long rvnCounter = 0;
    /* The run in the TLA+ model's terms, when -Dsim.tlaTraceDir is set (not in drift mode). */
    private final SimTrace trace;

    private LockSim(final SimWorld world, final Config config) {
        this.world = world;
        this.config = config;
        this.table = new SimDynamoDb.Table(TABLE, PK, config.sortKey ? SK : null);
        this.crashed = new boolean[config.clients];
        this.closed = new boolean[config.clients];
        this.closing = new boolean[config.clients];
        this.acquiring = new int[config.clients];
        this.trace = System.getProperty("sim.tlaTraceDir") != null && config.mode != Mode.DRIFT ? new SimTrace(world) : null;
    }

    /** Picks a random configuration for a mode from the world's seed. */
    static Config randomConfig(final SimWorld w, final Mode mode) {
        final Config c = new Config();
        c.mode = mode;
        c.clients = (int) w.between(2, 4);
        c.actorsPerClient = (int) w.between(1, 2);
        c.keys = (int) w.between(1, 2);
        c.sortKey = w.chance(0.3);
        c.backgroundHeartbeat = mode == Mode.CALM || mode == Mode.DRIFT || w.chance(0.8);
        c.lease = w.between(1000, 4000);
        c.heartbeatPeriod = w.between(c.lease / 8, c.lease / 3);
        c.duration = w.between(15_000, 40_000);
        c.staleHandles = w.chance(0.7);
        c.sessionMonitors = w.chance(0.5);
        c.sharedOwnerName = mode != Mode.DRIFT && w.chance(0.3);
        c.drift = mode == Mode.DRIFT ? 0.05 + 0.15 * w.random.nextDouble() : 0.0;
        // Drift matters only once a holder stops heartbeating while its own clock says it still holds the lock.
        c.crashChance = mode == Mode.LOSSY ? 0.03 : mode == Mode.DRIFT ? 0.1 : 0.0;
        // Later draws so earlier ones (and old seeds' configurations) are unchanged.
        c.actorsPerClient = w.chance(0.3) ? 3 : c.actorsPerClient;
        c.closeClient = mode != Mode.DRIFT && w.chance(0.3) ? (int) w.between(0, c.clients - 1) : -1;
        if (mode != Mode.DRIFT && w.chance(0.25)) {
            c.observationCache = (int) w.between(1, 2);
            c.keys = (int) w.between(2, 4);
        }
        c.smallClockOffsets = mode != Mode.DRIFT && w.chance(0.2);
        if (mode == Mode.DRIFT) {
            // Aim at the failure: one key, holders that stop heartbeating, waiters that keep trying.
            c.keys = 1;
            c.staleHandles = false;
            c.sessionMonitors = false;
        }
        return c;
    }

    /** Runs one simulation and returns its statistics; {@link Stats#failure} is set if a property failed. */
    static Stats run(final long seed, final Mode mode) throws InterruptedException {
        final SimWorld w = new SimWorld(seed);
        return run(w, randomConfig(w, mode));
    }

    static Stats run(final SimWorld w, final Config config) throws InterruptedException {
        final LockSim sim = new LockSim(w, config);
        w.trace("config " + config);
        w.run(sim::setup, config.duration + 20 * config.lease + 60_000, sim::check);
        sim.stats.failure = w.failure();
        sim.stats.traceHash = w.traceHash();
        sim.stats.fullTrace = w.fullTrace();
        if (sim.stats.failure != null) {
            sim.stats.trace = w.recentTrace();
        }
        if (sim.trace != null) {
            sim.stats.tlaTraces = sim.trace.write(java.nio.file.Paths.get(System.getProperty("sim.tlaTraceDir")),
                config.mode.name().toLowerCase() + "-" + w.seed);
        }
        return sim.stats;
    }

    private SimDynamoDb.Faults faultsFor() {
        final SimDynamoDb.Faults f = SimDynamoDb.Faults.calm();
        f.minLatency = 1;
        f.maxLatency = Math.max(2, this.config.heartbeatPeriod / 20);
        if (this.config.mode == Mode.LOSSY) {
            final double level = this.world.random.nextDouble();
            f.dropRequest = 0.03 * level;
            f.dropResponse = 0.03 * level;
            f.throttle = 0.02 * level;
            f.error500Before = 0.01 * level;
            f.error500After = 0.01 * level;
            f.error503 = 0.01 * level;
            f.slowChance = 0.02 * level;
            f.maxSlowLatency = this.world.between(this.config.heartbeatPeriod, 2 * this.config.lease);
            f.attemptTimeout = this.world.between(50, this.config.heartbeatPeriod);
            f.maxAttempts = (int) this.world.between(1, 4);
            f.backoff = this.world.between(5, 100);
        }
        return f;
    }

    private void setup() {
        for (int i = 0; i < this.config.clients; i++) {
            final int idx = i;
            final SimDynamoDb conn = new SimDynamoDb(this.world, this.table, "c" + i, faultsFor());
            final double rate = 1.0 + (this.config.drift == 0 ? 0 : (this.world.random.nextDouble() * 2 - 1) * this.config.drift);
            final long offset = this.config.smallClockOffsets ? this.world.between(-2 * this.config.lease, 2 * this.config.lease)
                : this.world.between(0, 1_000_000_000L);
            final SimClock clock = new SimClock(this.world, offset, rate);
            final AmazonDynamoDBLockClientOptions.AmazonDynamoDBLockClientOptionsBuilder b =
                new AmazonDynamoDBLockClientOptions.AmazonDynamoDBLockClientOptionsBuilder(conn, TABLE,
                    this.config.sharedOwnerName ? "shared-owner" : "owner-c" + i,
                    this.world.threadCreator())
                    .withPartitionKeyName(PK)
                    .withLeaseDuration(this.config.lease)
                    .withHeartbeatPeriod(this.config.heartbeatPeriod)
                    .withTimeUnit(TimeUnit.MILLISECONDS)
                    .withCreateHeartbeatBackgroundThread(this.config.backgroundHeartbeat)
                    .withClock(clock)
                    .withRecordVersionNumberGenerator(() -> "c" + idx + "-" + (this.rvnCounter++));
            if (this.config.sortKey) {
                b.withSortKeyName(SK);
            }
            if (this.config.observationCache > 0) {
                b.withMaxLockObservationCacheSize(this.config.observationCache);
            }
            conn.trace = this.trace;
            this.connections.add(conn);
            this.clocks.add(clock);
            this.clients.add(new AmazonDynamoDBLockClient(b.build()));
            this.world.trace("client c" + i + " rate=" + rate);
        }
        for (int i = 0; i < this.config.clients; i++) {
            for (int a = 0; a < this.config.actorsPerClient; a++) {
                final int idx = i;
                this.world.startActor("c" + i + "a" + a, () -> actor(idx));
            }
        }
        if (this.config.closeClient >= 0) {
            final int c = this.config.closeClient;
            final long at = this.world.between(this.config.lease, Math.max(this.config.lease + 1, this.config.duration - this.config.lease));
            this.world.startActor("closer", () -> closeClient(c, at));
        }
    }

    /* Closes client c at time `at`, while its other threads keep working, then checks what close() promises. */
    private void closeClient(final int c, final long at) {
        sleep(Math.max(0, at - this.world.now()));
        this.closing[c] = true;
        this.world.trace("close c" + c);
        try {
            this.clients.get(c).close();
        } catch (final java.io.IOException | RuntimeException e) {
            this.world.fail(new AssertionError("close() threw", e));
        }
        this.closed[c] = true;
        this.world.trace("closed c" + c);
        check();
    }

    private String keyName(final int k) {
        return "k" + k;
    }

    private String keyId(final String pk) {
        return this.config.sortKey ? pk + "/s" : pk;
    }

    private void sleep(final long ms) {
        try {
            this.world.sleep(ms);
        } catch (final InterruptedException e) {
            throw new AssertionError("actor interrupted", e);
        }
    }

    private static boolean expectedException(final Throwable t) {
        return t instanceof LockNotGrantedException || t instanceof LockCurrentlyUnavailableException || t instanceof SdkException
            || t instanceof IllegalArgumentException; // only from the deliberately bad session monitor; checked there
    }

    /** One actor: a loop of acquire, hold, release, with random options. */
    private void actor(final int c) {
        final AmazonDynamoDBLockClient client = this.clients.get(c);
        final List<LockItem> stale = new ArrayList<>();
        while (this.world.now() < this.config.duration && !this.crashed[c] && !this.closed[c]) {
            sleep(this.world.between(0, this.config.lease / 2));
            if (this.crashed[c] || this.closed[c]) {
                break;
            }
            if (this.world.chance(0.05)) {
                peek(c, client, keyName((int) this.world.between(0, this.config.keys - 1)));
                continue;
            }
            if (this.config.crashChance > 0 && this.world.chance(this.config.crashChance)) {
                crash(c);
                break;
            }
            if (!stale.isEmpty() && this.world.chance(0.3)) {
                useStale(c, client, stale.remove((int) this.world.between(0, stale.size() - 1)));
                continue;
            }
            final String pk = keyName((int) this.world.between(0, this.config.keys - 1));
            final LockItem item = acquire(c, client, pk);
            if (item == null) {
                continue;
            }
            hold(c, client, item);
            if (this.crashed[c]) {
                break;
            }
            if (this.config.staleHandles && this.world.chance(0.15)) {
                // Drop the handle without releasing it, and maybe use it much later.
                this.world.trace("abandon " + this.byItem.get(item));
                stale.add(item);
                continue;
            }
            release(c, client, item);
            if (this.config.staleHandles && this.world.chance(0.2)) {
                stale.add(item);
            }
        }
    }

    private void crash(final int c) {
        this.crashed[c] = true;
        this.connections.get(c).faults.partitioned = true;
        this.stats.crashes++;
        this.world.trace("crash c" + c + " (cut off from the table)");
    }

    private LockItem acquire(final int c, final AmazonDynamoDBLockClient client, final String pk) {
        final AcquireLockOptions.AcquireLockOptionsBuilder o = AcquireLockOptions.builder(pk)
            .withTimeUnit(TimeUnit.MILLISECONDS)
            .withRefreshPeriod(this.world.between(this.config.lease / 10, this.config.lease / 2))
            .withAdditionalTimeToWaitForLock(this.world.between(0, 2 * this.config.lease))
            .withDeleteLockOnRelease(this.world.chance(0.5))
            .withReplaceData(this.world.chance(0.5))
            .withShouldSkipBlockingWait(this.world.chance(0.3))
            .withReentrant(this.world.chance(0.2))
            .withUpdateExistingLockRecord(this.world.chance(0.3))
            .withAcquireReleasedLocksConsistently(this.world.chance(0.5))
            .withAcquireOnlyIfLockAlreadyExists(this.world.chance(0.05));
        final String extra = this.world.chance(0.25) ? "x" + c + "@" + this.world.now() : null;
        if (extra != null) {
            o.withAdditionalAttributes(java.util.Collections.singletonMap("extra", AttributeValue.builder().s(extra).build()));
        }
        final boolean badMonitor = this.config.sessionMonitors && this.world.chance(0.02);
        if (badMonitor) {
            // P14: a safe time not above the heartbeat period is rejected up front.
            o.withSessionMonitor(this.config.heartbeatPeriod, Optional.of(() -> { }));
        }
        if (this.config.sortKey) {
            o.withSortKey("s");
        }
        if (this.world.chance(0.5)) {
            o.withData(ByteBuffer.wrap(("d" + c + "@" + this.world.now()).getBytes(StandardCharsets.UTF_8)));
        }
        final Held[] monitored = new Held[1];
        long safe = -1;
        if (!badMonitor && this.config.sessionMonitors && this.world.chance(0.5)) {
            safe = this.world.between(this.config.heartbeatPeriod + 1, this.config.lease - 1);
            o.withSessionMonitor(safe, Optional.of(() -> callbackFired(monitored[0])));
        }
        final AcquireLockOptions options = o.build();
        final long start = this.world.now();
        final Map<String, AttributeValue> before = this.table.get(this.table.id(key(pk)));
        final boolean heldByOther = before != null && !before.containsKey("isReleased");
        final long readsBefore = this.connections.get(c).readsAnswered();
        // P11: a reentrant acquire returns the live handle this client is heartbeating for the key, if any.
        final LockItem mine = SimInternals.heldLock(client, LockItem.uniqueIdentifier(pk, sortKey()));
        final LockItem expectedReentrant = options.getReentrant() && mine != null && !mine.isExpired() ? mine : null;
        try {
            this.world.trace("acquire " + pk + " skip=" + options.shouldSkipBlockingWait() + " reentrant=" + options.getReentrant()
                + " update=" + options.getUpdateExistingLockRecord() + " delete=" + options.getDeleteLockOnRelease());
            final LockItem item;
            this.acquiring[c]++;
            try {
                item = client.acquireLock(options);
            } finally {
                this.acquiring[c]--;
            }
            traceHandle(c, item);
            final Held existing = this.byItem.get(item);
            if (expectedReentrant != null && item != expectedReentrant) {
                this.world.fail(new AssertionError("P11: a reentrant acquire did not return the held handle "
                    + this.byItem.get(expectedReentrant)));
            }
            if (existing != null) {
                if (!options.getReentrant()) {
                    this.world.fail(new AssertionError("P11: a non-reentrant acquire returned an existing handle " + existing));
                }
                this.world.trace("acquired again (reentrant) " + existing);
                return item;
            }
            if (badMonitor) {
                this.world.fail(new AssertionError("P14: acquire accepted a session monitor safe time equal to the heartbeat period"));
            }
            checkAcquiredItem(c, options, item);
            final Map<String, AttributeValue> rec = recordOf(item);
            if (extra != null && (!item.getAdditionalAttributes().containsKey("extra")
                || (rec != null && (!rec.containsKey("extra") || !extra.equals(rec.get("extra").s()))))) {
                this.world.fail(new AssertionError("P12: additional attribute not stored: handle "
                    + item.getAdditionalAttributes() + ", record " + rec));
            }
            final Held h = new Held(c, item, keyId(pk), this.world.now());
            h.monitorSafe = safe;
            monitored[0] = h;
            this.held.add(h);
            this.byItem.put(item, h);
            this.stats.acquired++;
            if (this.world.now() - start >= this.config.lease) {
                this.stats.steals++; // waited out another holder's lease
            }
            this.world.trace("acquired " + h);
            check();
            return item;
        } catch (final InterruptedException e) {
            throw new AssertionError(e);
        } catch (final RuntimeException e) {
            if (!expectedException(e)) {
                this.world.fail(new AssertionError("acquireLock threw an unexpected exception", e));
            }
            // P6: "acquireLock/tryAcquireLock will always poll DynamoDB for at least the leaseDuration period before
            // giving up, unless shouldSkipBlockingWait is true" (README). Checked when the lock was held, unchanged,
            // for the whole call and the caller read it at least once.
            final long waited = this.world.now() - start;
            if (e instanceof LockNotGrantedException && !(e instanceof LockCurrentlyUnavailableException)
                && !options.shouldSkipBlockingWait() && !options.getAcquireOnlyIfLockAlreadyExists() && heldByOther
                && this.connections.get(c).readsAnswered() > readsBefore // it saw the lock
                && before.equals(this.table.get(this.table.id(key(pk)))) // nobody wrote it meanwhile
                && waited < Long.parseLong(before.get("leaseDuration").s())) {
                this.world.fail(new AssertionError("P6: acquireLock gave up after " + waited + " ms, less than the lease "
                    + before.get("leaseDuration").s() + " ms of the lock it found held", e));
            }
            if (badMonitor) {
                if (!(e instanceof IllegalArgumentException)) {
                    this.world.fail(new AssertionError("P14: a bad session monitor gave " + e + ", not IllegalArgumentException"));
                }
                return null;
            }
            // P14: with shouldSkipBlockingWait, losing the race to another owner is LockCurrentlyUnavailableException.
            if (options.shouldSkipBlockingWait() && e instanceof LockNotGrantedException
                && e.getCause() instanceof software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException) {
                this.world.fail(new AssertionError("P14: skip-blocking acquire lost a race but threw LockNotGrantedException", e));
            }
            this.stats.acquireFailed++;
            this.world.trace("acquire " + pk + " failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private Optional<String> sortKey() {
        return this.config.sortKey ? Optional.of("s") : Optional.empty();
    }

    private static Optional<String> text(final Optional<ByteBuffer> b) {
        return b.map(x -> StandardCharsets.UTF_8.decode(x.duplicate()).toString());
    }

    private static Optional<String> recordData(final Map<String, AttributeValue> record) {
        return record == null || !record.containsKey("data") ? Optional.empty()
            : Optional.of(record.get("data").b().asUtf8String());
    }

    /** The table's record for a handle's key, if it still carries that handle's record version number. */
    private Map<String, AttributeValue> recordOf(final LockItem item) {
        final Map<String, AttributeValue> r = this.table.get(this.table.id(key(item.getPartitionKey())));
        return r != null && r.containsKey("recordVersionNumber")
            && item.getRecordVersionNumber().equals(r.get("recordVersionNumber").s()) ? r : null;
    }

    /** P12: the write that acquired the lock has the requested form, and the handle shows the record's data. */
    private void checkAcquiredItem(final int c, final AcquireLockOptions options, final LockItem item) {
        final String op = this.connections.get(c).lastAppliedOp();
        final String expected = options.getUpdateExistingLockRecord() ? "update" : "put";
        if (op != null && !op.equals(expected)) {
            this.world.fail(new AssertionError("P12: acquire with updateExistingLockRecord="
                + options.getUpdateExistingLockRecord() + " used " + op));
        }
        final Map<String, AttributeValue> record = recordOf(item);
        if (record != null && !recordData(record).equals(text(item.getData()))) {
            this.world.fail(new AssertionError("P12: acquired handle data " + text(item.getData()) + " but the record has "
                + recordData(record)));
        }
        if (options.getReplaceData() && options.getData().isPresent() && !text(item.getData()).equals(text(options.getData()))) {
            this.world.fail(new AssertionError("P12: replaceData acquire did not store the new data: " + text(item.getData())));
        }
        if (record != null && !record.get("ownerName").s().equals(item.getOwnerName())) {
            this.world.fail(new AssertionError("P12: acquired record has owner " + record.get("ownerName").s()));
        }
        // P19: an acquire that keeps the existing data (replaceData = false) of a released lock, with
        // acquireReleasedLocksConsistently, keeps the data that lock held when it took it, not older data.
        final Map<String, AttributeValue> prior = this.table.before(this.table.id(key(item.getPartitionKey())));
        if (record != null && prior != null && prior.containsKey("isReleased") && !options.getReplaceData()
            && recordData(prior).isPresent() && !recordData(record).equals(recordData(prior))) {
            if (options.getAcquireReleasedLocksConsistently()) {
                this.world.fail(new AssertionError("P19: a consistent acquire of a released lock replaced its data "
                    + recordData(prior) + " with " + recordData(record)));
            } else {
                this.stats.staleDataInherited++;
            }
        }
    }

    /* A session monitor callback ran (on a simulated thread). P9: once per acquisition, never after a release. */
    private void callbackFired(final Held h) {
        synchronized (this.stats) {
            this.stats.callbacks++;
        }
        if (h == null) {
            return; // fired before acquireLock returned
        }
        h.callbacks++;
        this.world.trace("callback " + h);
        if (h.callbacks > 1) {
            this.world.fail(new AssertionError("P9: a session monitor callback ran " + h.callbacks + " times for " + h));
        } else if ("true".equals(h.releaseResult)) {
            this.world.fail(new AssertionError("P9: a session monitor callback ran after releaseLock returned true: " + h));
        }
    }

    /*
     * P17: getLock on a lock this client does not hold returns a view, which must not look held: the getLock Javadoc
     * tells callers to check isExpired() to see whether they have the lock.
     */
    private void peek(final int c, final AmazonDynamoDBLockClient client, final String pk) {
        try {
            final Optional<LockItem> view = client.getLock(pk, sortKey());
            final LockItem tracked = SimInternals.heldLock(client, LockItem.uniqueIdentifier(pk, sortKey()));
            if (view.isPresent() && view.get() != tracked && !view.get().isExpired()) {
                this.world.fail(new AssertionError("P17: getLock(" + pk + ") on c" + c + " returned a view of a lock it does not"
                    + " hold that reports isExpired() == false"));
            }
        } catch (final RuntimeException e) {
            if (!expectedException(e)) {
                this.world.fail(new AssertionError("getLock threw an unexpected exception", e));
            }
        }
    }

    /* Logs what the caller now holds, for trace validation: the model must agree on RVN, lease start and lease. */
    private void traceHandle(final int c, final LockItem item) {
        if (this.trace != null) {
            this.trace.handle(SimDynamoDb.show(key(item.getPartitionKey())), "c" + c, item.getRecordVersionNumber(),
                this.clocks.get(c).toGlobal(item.getLookupTime()), item.getLeaseDuration());
        }
    }

    private Map<String, AttributeValue> key(final String pk) {
        final Map<String, AttributeValue> k = new java.util.HashMap<>();
        k.put(PK, AttributeValue.builder().s(pk).build());
        if (this.config.sortKey) {
            k.put(SK, AttributeValue.builder().s("s").build());
        }
        return k;
    }

    private void hold(final int c, final AmazonDynamoDBLockClient client, final LockItem item) {
        final int steps = (int) this.world.between(1, 4);
        for (int i = 0; i < steps && !this.crashed[c]; i++) {
            if (this.config.backgroundHeartbeat) {
                sleep(this.world.between(0, this.config.lease));
            } else {
                sleep(this.world.between(0, this.config.heartbeatPeriod));
            }
            if (!this.config.backgroundHeartbeat || this.world.chance(0.1)) {
                heartbeat(c, client, item);
            } else if (this.world.chance(0.05)) {
                try {
                    final long want = this.world.between(this.config.heartbeatPeriod, 2 * this.config.lease);
                    final long remaining = item.getLeaseDuration() - (this.clocks.get(c).millisecondTime() - item.getLookupTime());
                    final String rvnBefore = item.getRecordVersionNumber();
                    item.ensure(want, TimeUnit.MILLISECONDS);
                    // P13: ensure heartbeats with the requested lease exactly when less than that is left.
                    if (remaining <= want && item.getLeaseDuration() != want) {
                        this.world.fail(new AssertionError("P13: ensure(" + want + ") with " + remaining + " ms left did not set the lease"));
                    }
                    if (remaining > want && !rvnBefore.equals(item.getRecordVersionNumber())) {
                        this.world.fail(new AssertionError("P13: ensure(" + want + ") with " + remaining + " ms left sent a heartbeat"));
                    }
                    this.world.trace("ensure ok " + this.byItem.get(item));
                } catch (final RuntimeException e) {
                    if (!expectedException(e)) {
                        this.world.fail(new AssertionError("ensure threw an unexpected exception", e));
                    }
                    this.world.trace("ensure failed: " + e.getClass().getSimpleName());
                }
            }
        }
    }

    private void heartbeat(final int c, final AmazonDynamoDBLockClient client, final LockItem item) {
        try {
            final double r = this.world.random.nextDouble();
            final Optional<String> sent;
            if (r < 0.2) {
                final String d = "hb" + c + "@" + this.world.now();
                sent = Optional.of(d);
                client.sendHeartbeat(SendHeartbeatOptions.builder(item)
                    .withData(ByteBuffer.wrap(d.getBytes(StandardCharsets.UTF_8))).build());
            } else if (r < 0.3) {
                sent = Optional.empty();
                client.sendHeartbeat(SendHeartbeatOptions.builder(item).withDeleteData(true).build());
            } else {
                sent = null;
                client.sendHeartbeat(item);
            }
            traceHandle(c, item);
            // P12: a heartbeat with data (or deleteData) leaves that data on the record and on the handle.
            if (sent != null) {
                final Map<String, AttributeValue> record = recordOf(item);
                if (!text(item.getData()).equals(sent) || (record != null && !recordData(record).equals(sent))) {
                    this.world.fail(new AssertionError("P12: heartbeat data " + sent + " but handle has " + text(item.getData())
                        + " and record has " + (record == null ? "(changed)" : recordData(record))));
                }
            }
            this.world.trace("heartbeat ok " + this.byItem.get(item));
        } catch (final RuntimeException e) {
            if (!expectedException(e)) {
                this.world.fail(new AssertionError("sendHeartbeat threw an unexpected exception", e));
            }
            this.stats.heartbeatsLost++;
            this.world.trace("heartbeat failed " + this.byItem.get(item) + ": " + e.getClass().getSimpleName());
        }
    }

    private void release(final int c, final AmazonDynamoDBLockClient client, final LockItem item) {
        final Held h = this.byItem.get(item);
        final boolean delete = this.world.chance(0.5) ? item.getDeleteLockItemOnClose() : this.world.chance(0.5);
        final boolean bestEffort = this.world.chance(0.3);
        final ReleaseLockOptions.ReleaseLockOptionsBuilder o = ReleaseLockOptions.builder(item).withDeleteLock(delete)
            .withBestEffort(bestEffort);
        final String releaseData = !delete && this.world.chance(0.3) ? "rel" + c + "@" + this.world.now() : null;
        if (releaseData != null) {
            o.withData(ByteBuffer.wrap(releaseData.getBytes(StandardCharsets.UTF_8)));
        }
        final String rvn = item.getRecordVersionNumber();
        final String id = this.table.id(key(item.getPartitionKey()));
        final int writesBefore = this.table.writers(id).size();
        if (h != null) {
            h.releaseCalled = true;
        }
        try {
            this.world.trace("release " + h + " delete=" + delete);
            final boolean ok = client.releaseLock(o.build());
            if (h != null) {
                h.setRelease(ok ? "true" : "false");
            }
            this.world.trace("release " + h + " -> " + ok);
            final SimDynamoDb conn = this.connections.get(c);
            if (ok) {
                this.stats.released++;
                // P12: the release used the requested form, and stored its data.
                final String op = conn.lastAppliedOp();
                if (!bestEffort && op != null && !op.equals(delete ? "delete" : "update")) {
                    this.world.fail(new AssertionError("P12: release with deleteLock=" + delete + " used " + op + ": " + h));
                }
                if (!bestEffort && releaseData != null) {
                    final Map<String, AttributeValue> record = recordOf(item);
                    if (record != null && !Optional.of(releaseData).equals(recordData(record))) {
                        this.world.fail(new AssertionError("P12: release data " + releaseData + " but record has " + recordData(record)));
                    }
                }
                // P2: a successful release leaves the handle expired and the record free.
                if (!item.isExpired()) {
                    this.world.fail(new AssertionError("P2: releaseLock returned true but the handle is not expired: " + h));
                }
                // With bestEffort, true also covers "the write failed with SdkClientException; the lock will expire".
                final Map<String, AttributeValue> now = this.table.get(this.table.id(key(item.getPartitionKey())));
                if (!bestEffort && now != null && !now.containsKey("isReleased") && rvn.equals(now.get("recordVersionNumber").s())) {
                    this.world.fail(new AssertionError("P2: releaseLock returned true but the record is still held: " + h));
                }
            } else {
                this.stats.releaseFalse++;
                // P3: false means someone else had the lock, so this call changed nothing.
                // Did this call write the lock? (Judged by the table, not a per-thread flag: a release of an already
                // released handle makes no call at all.)
                final java.util.List<String> mine = this.table.writers(id).subList(writesBefore, this.table.writers(id).size());
                if (mine.contains(Thread.currentThread().getName())) {
                    // bugs/release-returns-false-after-retried-delete.md. Since the fix, false after an applied attempt
                    // happens only if another client wrote the lock between that attempt and the retry: the client
                    // cannot tell that from "someone else had it first". If nobody else wrote it, false is a bug.
                    final java.util.List<String> during = this.table.writers(id).subList(writesBefore, this.table.writers(id).size());
                    final String me = Thread.currentThread().getName();
                    final boolean othersWrote = during.stream().anyMatch(w -> !w.equals(me));
                    if (!othersWrote) {
                        this.stats.releaseFalseButApplied++;
                        this.world.fail(new AssertionError("P3: releaseLock returned false but its own write took effect: " + h));
                    } else {
                        this.stats.releaseFalseRaced++;
                    }
                }
            }
        } catch (final RuntimeException e) {
            if (!expectedException(e)) {
                this.world.fail(new AssertionError("releaseLock threw an unexpected exception", e));
            }
            this.stats.releaseThrew++;
            if (h != null) {
                h.setRelease("threw");
            }
            this.world.trace("release " + h + " threw " + e.getClass().getSimpleName());
            if (bestEffort) {
                // ReleaseLockOptions.withBestEffort: "any exception when calling DynamoDB will be ignored".
                this.world.fail(new AssertionError("P16: a bestEffort release threw " + e, e));
            }
        }
        if (this.world.chance(0.2)) {
            // P4: once release was called, the handle cannot be kept alive with ensure.
            try {
                item.ensure(1, TimeUnit.MILLISECONDS);
                this.world.fail(new AssertionError("P4: ensure succeeded on a handle after releaseLock: " + h));
            } catch (final LockNotGrantedException expected) {
                // expected
            }
        }
        check();
    }

    private void useStale(final int c, final AmazonDynamoDBLockClient client, final LockItem item) {
        this.stats.staleOps++;
        final Held h = this.byItem.get(item);
        final double r = this.world.random.nextDouble();
        try {
            if (r < 0.4) {
                if (h != null) {
                    h.releaseCalled = true;
                }
                this.world.trace("stale release " + h);
                final boolean ok = this.world.chance(0.5) ? client.releaseLock(item)
                    : client.releaseLock(ReleaseLockOptions.builder(item).withDeleteLock(false)
                        .withData(ByteBuffer.wrap(("rel2-" + c + "@" + this.world.now()).getBytes(StandardCharsets.UTF_8))).build());
                this.world.trace("stale release -> " + ok);
                if (h != null) {
                    h.setRelease(ok ? "true" : "false");
                }
                if (h != null) {
                    h.releaseCalled = true;
                }
            } else if (r < 0.7) {
                if (h != null) {
                    h.releaseCalled = true;
                }
                this.world.trace("stale close " + h);
                item.close();
                if (h != null) {
                    h.setRelease("close"); // LockItem.close() returns nothing; treat it as a completed release
                }
                if (h != null) {
                    h.releaseCalled = true;
                }
            } else {
                this.world.trace("stale heartbeat " + h);
                client.sendHeartbeat(item);
                this.world.trace("stale heartbeat ok");
            }
        } catch (final RuntimeException e) {
            if (!expectedException(e)) {
                this.world.fail(new AssertionError("stale-handle operation threw an unexpected exception", e));
            }
            this.world.trace("stale op threw " + e.getClass().getSimpleName());
            if (h != null && h.releaseCalled) {
                h.setRelease("threw");
            }
        }
        check();
    }

    /** Checks the properties that must hold at every instant. Runs on the driver or an actor, never concurrently. */
    private void check() {
        if (this.world.failure() != null) {
            return;
        }
        // P1: at most one live handle per lock.
        final Map<String, List<Held>> live = new java.util.TreeMap<>();
        for (final Held h : this.held) {
            if (!h.item.isExpired()) {
                live.computeIfAbsent(h.key, k -> new ArrayList<>()).add(h);
            }
        }
        for (final Map.Entry<String, List<Held>> e : live.entrySet()) {
            this.stats.maxLive = Math.max(this.stats.maxLive, e.getValue().size());
            if (e.getValue().size() > 1) {
                this.world.fail(new AssertionError("P1: lock " + e.getKey() + " has " + e.getValue().size()
                    + " live handles at once: " + e.getValue()));
                return;
            }
        }
        // P11: hasLock is true only for a lock the client holds through a live handle.
        for (int c = 0; c < this.clients.size(); c++) {
            for (int k = 0; k < this.config.keys; k++) {
                if (this.clients.get(c).hasLock(keyName(k), sortKey())) {
                    boolean found = false;
                    for (final Held h : this.held) {
                        found |= h.client == c && h.key.equals(keyId(keyName(k))) && !h.item.isExpired();
                    }
                    if (!found) {
                        this.world.fail(new AssertionError("P11: client c" + c + " hasLock(" + keyName(k) + ") with no live handle"));
                        return;
                    }
                }
            }
        }
        // P18: after close() returns, the client holds and heartbeats nothing, and its threads have stopped.
        for (int c = 0; c < this.clients.size(); c++) {
            if (!this.closed[c] || this.acquiring[c] > 0) {
                continue;
            }
            final AmazonDynamoDBLockClient client = this.clients.get(c);
            String broken = null;
            if (SimInternals.lockCount(client) != 0) {
                broken = SimInternals.lockCount(client) + " locks still tracked: " + SimInternals.lockIds(client);
            } else if (SimInternals.monitorCount(client) != 0) {
                broken = SimInternals.monitorCount(client) + " session monitors still registered";
            } else if (SimInternals.heartbeatThreadAlive(client)) {
                broken = "the heartbeat thread is still running";
            } else {
                for (final Held h : this.held) {
                    if (h.client == c && !h.item.isExpired()) {
                        broken = "a handle is still live: " + h;
                        break;
                    }
                }
            }
            if (broken != null) {
                this.world.fail(new AssertionError("P18: after close() of c" + c + ", " + broken));
                return;
            }
        }
        // P9: a lock whose lease ran out without a release (or after a release that threw, which deliberately keeps
        // the monitor) had its danger-zone callback first. Timing uses the lease, not isExpired(), which a release
        // makes true at once.
        for (final Held h : this.held) {
            if (h.monitorSafe < 0 || h.callbacks > 0 || this.closing[h.client]
                || (h.releaseResult != null && !"threw".equals(h.releaseResult))) {
                continue;
            }
            boolean superseded = false; // a newer acquisition of the key by this client replaces the monitor, by design
            for (final Held n : this.held) {
                superseded |= n != h && n.client == h.client && n.key.equals(h.key) && n.acquiredAt > h.acquiredAt;
            }
            if (superseded) {
                continue;
            }
            final long sinceRenewal = this.clocks.get(h.client).millisecondTime() - h.item.getLookupTime();
            if (sinceRenewal > h.item.getLeaseDuration()) {
                this.world.fail(new AssertionError("P9: the lease ran out (" + sinceRenewal + " ms since renewal, lease "
                    + h.item.getLeaseDuration() + ", safe time " + h.monitorSafe + ") and the session monitor never warned: " + h));
                return;
            }
        }
        // P15: a live handle whose acquisition still owns the lock in the table is the one the client tracks (and
        // so heartbeats). Otherwise the client has silently stopped keeping a lock it holds.
        for (final Held h : this.held) {
            if (h.releaseCalled || this.crashed[h.client] || this.closing[h.client] || h.item.isExpired()) {
                continue; // close() releases a closing client's locks itself (P18 checks the result)
            }
            final Map<String, AttributeValue> rec = this.table.get(this.table.id(key(h.item.getPartitionKey())));
            if (rec == null || rec.containsKey("isReleased")
                || !this.table.sameAcquisition(h.acquireRvn, rec.get("recordVersionNumber").s())) {
                continue;
            }
            final LockItem tracked = SimInternals.heldLock(this.clients.get(h.client), h.item.getUniqueIdentifier());
            if (tracked != h.item) {
                this.world.fail(new AssertionError("P15: a live handle that still owns the lock is not tracked by its client"
                    + " (tracked: " + (tracked == null ? "nothing" : this.byItem.get(tracked)) + "): " + h));
                return;
            }
        }
        // P5: with no faults, a lock that the background thread heartbeats stays held until it is released.
        if (this.config.mode == Mode.CALM && this.config.backgroundHeartbeat) {
            for (final Held h : this.held) {
                if (!h.releaseCalled && !this.crashed[h.client] && !this.closing[h.client] && h.item.isExpired()) {
                    this.world.fail(new AssertionError("P5: a heartbeated lock expired before release, with no faults: " + h));
                    return;
                }
            }
        }
    }
}
