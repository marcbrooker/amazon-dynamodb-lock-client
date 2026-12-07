package com.amazonaws.services.dynamodbv2;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;

/**
 * A fake DynamoDB for a {@link SimWorld}: one linearizable table ({@link Table}) shared by many connections
 * ({@link SimDynamoDb}), each with its own faults.
 * <p>
 * A call models what the AWS SDK does around one API call: up to {@code maxAttempts} attempts, each of which travels
 * to the table (taking simulated time), may be applied atomically, and travels back. An attempt can fail before it is
 * applied (lost request, throttling, 500, 503) or after (lost response, 500), and the SDK then retries it. So a
 * caller can see a ConditionalCheckFailedException for a write that its own earlier attempt applied, or an exception
 * for a write that took effect, exactly as with the real SDK.
 */
final class SimDynamoDb implements DynamoDbClient {

    /** Per-attempt fault probabilities and timing for one connection. All times in global milliseconds. */
    static final class Faults {
        double dropRequest;
        double dropResponse;
        double throttle;
        double error500Before;
        double error500After;
        double error503;
        long minLatency = 1;
        long maxLatency = 10;
        double slowChance;
        long maxSlowLatency = 0;
        long attemptTimeout = 200;
        int maxAttempts = 1;
        long backoff = 25;
        /** How long a SLOW_RESPONSE attempt's answer takes, after the write is applied. */
        long slowResponse = 0;
        /** When true every attempt is lost: the client is cut off from the table. */
        volatile boolean partitioned;

        static Faults calm() {
            return new Faults();
        }
    }

    /** The table: items by key, plus a little history for the oracle. */
    static final class Table {
        final String name;
        final String partitionKeyName;
        final String sortKeyName; // null if none
        private final Map<String, Map<String, AttributeValue>> items = new TreeMap<>();
        long writes;
        /* For each RVN that an applied heartbeat replaced, the RVN it wrote: each acquisition's chain of RVNs. */
        private final Map<String, String> successor = new HashMap<>();
        /* The item before the last applied write to each key (null if it was absent). */
        private final Map<String, Map<String, AttributeValue>> before = new HashMap<>();

        /** Whether {@code rvn} is {@code start} or a later RVN of the same acquisition (reached by heartbeats). */
        boolean sameAcquisition(final String start, final String rvn) {
            String r = start;
            for (int i = 0; r != null && i < 100_000; i++) {
                if (r.equals(rvn)) {
                    return true;
                }
                r = this.successor.get(r);
            }
            return false;
        }

        /* For each key, the names of the threads whose writes were applied, in order. */
        private final Map<String, java.util.List<String>> writers = new HashMap<>();

        /** The applied writes to this key so far, by connection name. */
        java.util.List<String> writers(final String id) {
            return this.writers.computeIfAbsent(id, k -> new java.util.ArrayList<>());
        }

        /** The item as it was just before the last applied write to this key, or null. */
        Map<String, AttributeValue> before(final String id) {
            return this.before.get(id);
        }

        Table(final String name, final String partitionKeyName, final String sortKeyName) {
            this.name = name;
            this.partitionKeyName = partitionKeyName;
            this.sortKeyName = sortKeyName;
        }

        Set<String> keyNames() {
            final Set<String> s = new HashSet<>();
            s.add(this.partitionKeyName);
            if (this.sortKeyName != null) {
                s.add(this.sortKeyName);
            }
            return s;
        }

        String id(final Map<String, AttributeValue> key) {
            final Set<String> names = keyNames();
            if (!key.keySet().containsAll(names) || (key.size() != names.size() && !key.keySet().containsAll(names))) {
                throw new SimExpressions.Invalid("The provided key element does not match the schema");
            }
            final AttributeValue pk = key.get(this.partitionKeyName);
            final AttributeValue sk = this.sortKeyName == null ? null : key.get(this.sortKeyName);
            if (pk == null || pk.s() == null || (this.sortKeyName != null && (sk == null || sk.s() == null))) {
                throw new SimExpressions.Invalid("The provided key element does not match the schema");
            }
            return pk.s().length() + ":" + pk.s() + (sk == null ? "" : "/" + sk.s());
        }

        Map<String, AttributeValue> keyOf(final Map<String, AttributeValue> item) {
            final Map<String, AttributeValue> k = new HashMap<>();
            for (final String n : keyNames()) {
                k.put(n, item.get(n));
            }
            return k;
        }

        /** A copy of the item, or null. */
        Map<String, AttributeValue> get(final String id) {
            final Map<String, AttributeValue> i = this.items.get(id);
            return i == null ? null : new HashMap<>(i);
        }

        Map<String, Map<String, AttributeValue>> snapshot() {
            return Collections.unmodifiableMap(this.items);
        }
    }

    /** What happens to one attempt. */
    enum Fault { NONE, DROP_REQUEST, DROP_RESPONSE, THROTTLE, E500_BEFORE, E500_AFTER, E503, SLOW_RESPONSE }

    /* Faults for the next attempts, used before any random fault; for scripted scenario tests. */
    private final java.util.ArrayDeque<Fault> script = new java.util.ArrayDeque<>();

    /** Makes the next attempts (of any call on this connection) have these faults, in order. */
    void script(final Fault... faults) {
        this.script.addAll(java.util.Arrays.asList(faults));
    }

    private final SimWorld world;
    private final Table table;
    final String name;
    final Faults faults;
    /* Whether any attempt of the last call made on each thread was applied to the table. */
    private final ThreadLocal<Boolean> lastCallApplied = ThreadLocal.withInitial(() -> false);
    long calls;
    /** Attempts made, counting SDK retries. */
    long attempts;

    /** A connection with no world: every call is applied at once, with no faults. For contract tests. */
    SimDynamoDb(final Table table) {
        this(null, table, "direct", Faults.calm());
    }

    SimDynamoDb(final SimWorld world, final Table table, final String name, final Faults faults) {
        this.world = world;
        this.table = table;
        this.name = name;
        this.faults = faults;
    }

    /* Reads answered to each thread, so the oracle can tell whether a caller saw the table. */
    private final ThreadLocal<long[]> readsAnswered = ThreadLocal.withInitial(() -> new long[1]);

    /* Per thread: which write the last call applied ("put", "update", "delete"), and how many reads it started. */
    private final ThreadLocal<String> lastAppliedOp = new ThreadLocal<>();
    private final ThreadLocal<long[]> readCalls = ThreadLocal.withInitial(() -> new long[1]);

    /** The kind of write the last call on this thread applied, or null if it applied none. */
    String lastAppliedOp() {
        return this.lastCallApplied.get() ? this.lastAppliedOp.get() : null;
    }

    /** How many read calls (not attempts) this thread has made on this connection. */
    long readCalls() {
        return this.readCalls.get()[0];
    }

    /** How many reads this thread has had answered on this connection. */
    long readsAnswered() {
        return this.readsAnswered.get()[0];
    }

    /** Whether the last call this thread made had at least one attempt applied to the table. */
    boolean lastCallApplied() {
        return this.lastCallApplied.get();
    }

    @Override
    public String serviceName() {
        return "dynamodb";
    }

    @Override
    public void close() {
    }

    private interface Apply<R> {
        R apply();
    }

    /** What the trace needs to know about one call (see SimTrace). */
    private static final class Traced {
        final String key;
        final String tableId;
        final String kind;      // model kind for writes; "read" for reads
        final String newRvn;
        final String condRvn;
        final long lease;
        int id;
        boolean reached;

        Traced(final String key, final String tableId, final String kind, final String newRvn, final String condRvn,
            final long lease) {
            this.key = key;
            this.tableId = tableId;
            this.kind = kind;
            this.newRvn = newRvn;
            this.condRvn = condRvn;
            this.lease = lease;
        }
    }

    /** Where to log calls in the model's terms, or null. */
    SimTrace trace;

    private Fault pick(final boolean write) {
        final Faults f = this.faults;
        if (f.partitioned) {
            return Fault.DROP_REQUEST;
        }
        if (!this.script.isEmpty()) {
            return this.script.removeFirst();
        }
        final double r = this.world.random.nextDouble();
        double acc = 0;
        if (r < (acc += f.dropRequest)) {
            return Fault.DROP_REQUEST;
        }
        if (r < (acc += f.dropResponse)) {
            return Fault.DROP_RESPONSE;
        }
        if (r < (acc += f.throttle)) {
            return Fault.THROTTLE;
        }
        if (r < (acc += f.error500Before)) {
            return Fault.E500_BEFORE;
        }
        if (write && r < (acc += f.error500After)) {
            return Fault.E500_AFTER;
        }
        if (r < (acc += f.error503)) {
            return Fault.E503;
        }
        return Fault.NONE;
    }

    private long latency() {
        final Faults f = this.faults;
        if (f.slowChance > 0 && this.world.chance(f.slowChance)) {
            return this.world.between(f.maxLatency, Math.max(f.maxLatency, f.maxSlowLatency));
        }
        return this.world.between(f.minLatency, f.maxLatency);
    }

    private void pause(final long ms) {
        try {
            this.world.sleep(ms);
        } catch (final InterruptedException e) {
            // The SDK turns an interrupt during a call into an AbortedException (an SdkClientException).
            Thread.currentThread().interrupt();
            throw SdkClientException.builder().message("Thread was interrupted").cause(e).build();
        }
    }

    private static DynamoDbException serviceError(final int status, final String code) {
        return (DynamoDbException) DynamoDbException.builder().statusCode(status)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage(code).build())
            .message(code).build();
    }

    private <R> R call(final String op, final String what, final boolean write, final Traced t, final Apply<R> apply) {
        if (this.trace == null || t == null || this.world == null || !write) {
            return callInner(op, what, write, this.trace == null ? null : t, apply);
        }
        t.id = this.trace.send(t.key, this.name, t.kind, t.newRvn, t.condRvn, t.lease);
        String out = "err";
        try {
            final R r = callInner(op, what, write, t, apply);
            out = "ok";
            return r;
        } catch (final ConditionalCheckFailedException e) {
            out = "ccf";
            throw e;
        } catch (final SimWorld.Stopped e) {
            out = null;
            throw e;
        } finally {
            if (out != null) {
                if (!t.reached) {
                    this.trace.lose(t.key, this.name, t.id);
                }
                this.trace.reply(t.key, this.name, t.id, out);
            }
        }
    }

    private <R> R callInner(final String op, final String what, final boolean write, final Traced t, final Apply<R> apply) {
        this.calls++;
        this.lastCallApplied.set(false);
        if (!write) {
            this.readCalls.get()[0]++;
        }
        if (this.world == null) {
            // Direct mode (contract tests): no time, no faults; malformed requests throw at once.
            try {
                final R r;
                synchronized (this.table) { // direct mode may be called from many real threads
                    r = apply.apply();
                }
                this.lastCallApplied.set(write);
                return r;
            } catch (final SimExpressions.Invalid e) {
                throw serviceError(400, "ValidationException: " + e.getMessage());
            }
        }
        RuntimeException last = null;
        for (int attempt = 1; attempt <= Math.max(1, this.faults.maxAttempts); attempt++) {
            if (attempt > 1) {
                pause(this.world.between(0, this.faults.backoff));
            }
            this.attempts++;
            final Fault fault = pick(write);
            final long out = latency();
            if (fault == Fault.DROP_REQUEST) {
                pause(Math.max(out, this.faults.attemptTimeout));
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " lost request");
                last = SdkClientException.builder().message("simulated: request lost (attempt timeout)").build();
                continue;
            }
            pause(out);
            if (fault == Fault.THROTTLE) {
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " throttled");
                last = ProvisionedThroughputExceededException.builder().statusCode(400).message("simulated throttle")
                    .awsErrorDetails(AwsErrorDetails.builder().errorCode("ProvisionedThroughputExceededException").build()).build();
                pause(latency());
                continue;
            }
            if (fault == Fault.E500_BEFORE) {
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " 500 before apply");
                last = serviceError(500, "InternalServerError");
                pause(latency());
                continue;
            }
            if (fault == Fault.E503) {
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " 503");
                last = serviceError(503, "ServiceUnavailable");
                pause(latency());
                continue;
            }
            // The attempt reaches the table: apply it atomically.
            R result;
            RuntimeException error = null;
            try {
                result = apply.apply();
                if (write) {
                    this.lastCallApplied.set(true);
                    this.lastAppliedOp.set(op);
                    this.table.writes++;
                }
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " applied");
            } catch (final ConditionalCheckFailedException e) {
                result = null;
                error = e;
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " condition failed");
            } catch (final SimExpressions.Invalid e) {
                // A malformed request is a bug in the client, never a fault to tolerate.
                this.world.fail(new AssertionError("DynamoDB would reject " + op + " " + what + ": " + e.getMessage(), e));
                throw serviceError(400, "ValidationException");
            }
            if (t != null && write && !t.reached) {
                this.trace.apply(t.key, this.name, t.id, error == null);
            }
            if (t != null) {
                t.reached = true;
            }
            if (t != null && !write && fault != Fault.DROP_RESPONSE) {
                // Only the attempt whose answer reaches the client is an observation.
                final Map<String, AttributeValue> now = this.table.get(t.tableId);
                this.trace.read(t.key, this.name, now == null ? null : now.get("recordVersionNumber").s());
            }
            final long back = latency();
            if (fault == Fault.DROP_RESPONSE) {
                pause(Math.max(back, this.faults.attemptTimeout - out));
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " lost response");
                last = SdkClientException.builder().message("simulated: response lost (attempt timeout)").build();
                continue;
            }
            pause(fault == Fault.SLOW_RESPONSE ? Math.max(back, this.faults.slowResponse) : back);
            if (fault == Fault.E500_AFTER) {
                this.world.trace(this.name + " " + op + " " + what + " attempt " + attempt + " 500 after apply");
                last = serviceError(500, "InternalServerError");
                continue;
            }
            if (error != null) {
                throw error; // not retried by the SDK
            }
            if (!write) {
                this.readsAnswered.get()[0]++;
            }
            return result;
        }
        throw last;
    }

    private static ConditionalCheckFailedException ccf() {
        return (ConditionalCheckFailedException) ConditionalCheckFailedException.builder().statusCode(400)
            .awsErrorDetails(AwsErrorDetails.builder().errorCode("ConditionalCheckFailedException").build())
            .message("The conditional request failed").build();
    }

    private void checkTable(final String tableName) {
        if (!this.table.name.equals(tableName)) {
            throw new SimExpressions.Invalid("Requested resource not found: " + tableName);
        }
    }

    static String show(final Map<String, AttributeValue> key) {
        final StringBuilder b = new StringBuilder();
        for (final Map.Entry<String, AttributeValue> e : new TreeMap<>(key).entrySet()) {
            b.append(e.getValue().s());
        }
        return b.toString();
    }

    private static String sval(final Map<String, AttributeValue> values, final String k) {
        final AttributeValue v = values == null ? null : values.get(k);
        return v == null ? null : v.s();
    }

    /* The model's kind for an acquire, from its condition. */
    private static String acquireKind(final String cond) {
        if (cond.contains("attribute_not_exists")) {
            return "acqNew";
        }
        return cond.contains("#ir") ? "acqRel" : "acqExp";
    }

    /* The value an update expression SETs for an attribute, through the request's names and values. */
    private static String setValue(final UpdateItemRequest r, final String attribute) {
        for (final Map.Entry<String, String> n : r.expressionAttributeNames().entrySet()) {
            if (n.getValue().equals(attribute) && n.getKey().startsWith("#k")) {
                return sval(r.expressionAttributeValues(), ":v" + n.getKey().substring(2));
            }
        }
        return null;
    }

    private Traced traced(final PutItemRequest r) {
        final Map<String, AttributeValue> key = this.table.keyOf(r.item());
        return new Traced(show(key), this.table.id(key), acquireKind(r.conditionExpression()),
            sval(r.item(), "recordVersionNumber"), sval(r.expressionAttributeValues(), ":rvn"),
            Long.parseLong(sval(r.item(), "leaseDuration")));
    }

    private Traced traced(final UpdateItemRequest r) {
        final String u = r.updateExpression();
        final String key = show(r.key());
        final String id = this.table.id(r.key());
        final String cond = sval(r.expressionAttributeValues(), ":rvn");
        if (u.startsWith("SET #ld")) {
            return new Traced(key, id, "hb", sval(r.expressionAttributeValues(), ":newRvn"), cond,
                Long.parseLong(sval(r.expressionAttributeValues(), ":ld")));
        }
        if (u.startsWith("SET #ir")) {
            return new Traced(key, id, "rel", null, cond, 0);
        }
        return new Traced(key, id, acquireKind(r.conditionExpression()), setValue(r, "recordVersionNumber"), cond,
            Long.parseLong(setValue(r, "leaseDuration")));
    }

    @Override
    public GetItemResponse getItem(final GetItemRequest request) {
        return call("get", show(request.key()), false,
            this.trace == null ? null : new Traced(show(request.key()), this.table.id(request.key()), "read", null, null, 0), () -> {
            checkTable(request.tableName());
            if (!Boolean.TRUE.equals(request.consistentRead())) {
                // Eventually consistent reads could return stale items; the client must never use them.
                throw new SimExpressions.Invalid("lock client issued an eventually consistent read");
            }
            final Map<String, AttributeValue> item = this.table.get(this.table.id(request.key()));
            return item == null ? GetItemResponse.builder().build() : GetItemResponse.builder().item(item).build();
        });
    }

    @Override
    public PutItemResponse putItem(final PutItemRequest request) {
        return call("put", show(this.table.keyOf(request.item())), true, this.trace == null ? null : traced(request), () -> {
            checkTable(request.tableName());
            final String id = this.table.id(this.table.keyOf(request.item()));
            final Map<String, AttributeValue> existing = this.table.get(id);
            final SimExpressions.Context ctx = new SimExpressions.Context(request.expressionAttributeNames(),
                request.expressionAttributeValues());
            final boolean ok = request.conditionExpression() == null
                || SimExpressions.condition(request.conditionExpression(), ctx, existing);
            ctx.checkAllUsed();
            if (!ok) {
                throw ccf();
            }
            this.table.before.put(id, existing);
            this.table.writers(id).add(Thread.currentThread().getName());
            this.table.items.put(id, new HashMap<>(request.item()));
            return PutItemResponse.builder().build();
        });
    }

    @Override
    public UpdateItemResponse updateItem(final UpdateItemRequest request) {
        return call("update", show(request.key()), true, this.trace == null ? null : traced(request), () -> {
            checkTable(request.tableName());
            final String id = this.table.id(request.key());
            final Map<String, AttributeValue> existing = this.table.get(id);
            final SimExpressions.Context ctx = new SimExpressions.Context(request.expressionAttributeNames(),
                request.expressionAttributeValues());
            final boolean ok = request.conditionExpression() == null
                || SimExpressions.condition(request.conditionExpression(), ctx, existing);
            final Map<String, AttributeValue> base = existing == null ? new HashMap<>(request.key()) : existing;
            final Map<String, AttributeValue> updated = SimExpressions.update(request.updateExpression(), ctx, base,
                this.table.keyNames());
            ctx.checkAllUsed();
            if (!ok) {
                throw ccf();
            }
            this.table.before.put(id, existing);
            this.table.writers(id).add(Thread.currentThread().getName());
            if (request.updateExpression().startsWith("SET #ld") && existing != null) {
                this.table.successor.put(existing.get("recordVersionNumber").s(), updated.get("recordVersionNumber").s());
            }
            this.table.items.put(id, updated);
            return UpdateItemResponse.builder().build();
        });
    }

    @Override
    public DeleteItemResponse deleteItem(final DeleteItemRequest request) {
        return call("delete", show(request.key()), true, this.trace == null ? null
            : new Traced(show(request.key()), this.table.id(request.key()), "del", null,
                sval(request.expressionAttributeValues(), ":rvn"), 0), () -> {
            checkTable(request.tableName());
            final String id = this.table.id(request.key());
            final Map<String, AttributeValue> existing = this.table.get(id);
            final SimExpressions.Context ctx = new SimExpressions.Context(request.expressionAttributeNames(),
                request.expressionAttributeValues());
            final boolean ok = request.conditionExpression() == null
                || SimExpressions.condition(request.conditionExpression(), ctx, existing);
            ctx.checkAllUsed();
            if (!ok) {
                throw ccf();
            }
            this.table.before.put(id, existing);
            this.table.writers(id).add(Thread.currentThread().getName());
            this.table.items.remove(id);
            return DeleteItemResponse.builder().build();
        });
    }
}
