package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.DeleteTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemResponse;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

import com.amazonaws.services.dynamodbv2.model.LockCurrentlyUnavailableException;
import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;

/**
 * The fake table must judge every request the client sends the way DynamoDB does. This test runs real lock
 * clients against DynamoDB Local, sends each request to the fake as well, and checks that both give the same
 * outcome (success, condition failed, or rejected) and leave the same item.
 * <p>
 * Needs DynamoDB Local on localhost:8000, for example
 * {@code docker run -d -p 127.0.0.1:8000:8000 amazon/dynamodb-local:1.21.0}; skipped if it is not there.
 * Run with {@code mvn test -Dsim.groups=contract -Dsim.excludedGroups=}.
 */
@Tag("contract")
class FakeContractTest {
    private static final String ENDPOINT = System.getProperty("ddb.endpoint", "http://localhost:8000");
    private static final long LEASE = 300;

    /** Sends every call to DynamoDB Local and to the fake, and compares. */
    private static final class Diff implements DynamoDbClient {
        final DynamoDbClient real;
        final SimDynamoDb fake;
        final SimDynamoDb.Table table;
        final List<String> mismatches;
        final Map<String, Integer> outcomes;
        /* The last write, for replaying it as an SDK retry would. */
        Runnable lastWrite = () -> { };
        int calls;

        Diff(final DynamoDbClient real, final SimDynamoDb.Table table, final List<String> mismatches,
            final Map<String, Integer> outcomes) {
            this.outcomes = outcomes;
            this.real = real;
            this.table = table;
            this.fake = new SimDynamoDb(table);
            this.mismatches = mismatches;
        }

        @Override
        public String serviceName() {
            return "dynamodb";
        }

        @Override
        public void close() {
        }

        private static String kind(final RuntimeException e) {
            if (e == null) {
                return "ok";
            }
            if (e instanceof ConditionalCheckFailedException) {
                return "condition-failed";
            }
            if (e instanceof DynamoDbException && ((DynamoDbException) e).statusCode() == 400) {
                return "rejected";
            }
            return "other:" + e.getClass().getSimpleName();
        }

        private <R> R both(final String what, final Map<String, AttributeValue> key, final Supplier<R> realCall,
            final Supplier<?> fakeCall) {
            this.calls++;
            R result = null;
            RuntimeException realError = null;
            try {
                result = realCall.get();
            } catch (final RuntimeException e) {
                realError = e;
            }
            RuntimeException fakeError = null;
            Object fakeResult = null;
            try {
                fakeResult = fakeCall.get();
            } catch (final RuntimeException e) {
                fakeError = e;
            }
            this.outcomes.merge(what.split(" ")[0] + "/" + kind(realError), 1, Integer::sum);
            if (!kind(realError).equals(kind(fakeError))) {
                this.mismatches.add(what + ": DynamoDB Local " + kind(realError) + " (" + message(realError) + "), fake "
                    + kind(fakeError) + " (" + message(fakeError) + ")");
            } else if (result instanceof GetItemResponse) {
                final Map<String, AttributeValue> r = ((GetItemResponse) result).item();
                final Map<String, AttributeValue> f = ((GetItemResponse) fakeResult).item();
                if (!norm(r).equals(norm(f))) {
                    this.mismatches.add(what + ": items differ: DynamoDB Local " + norm(r) + ", fake " + norm(f));
                }
            }
            if (!(result instanceof GetItemResponse)) {
                final Map<String, AttributeValue> r = this.real.getItem(GetItemRequest.builder().tableName(this.table.name)
                    .key(key).consistentRead(true).build()).item();
                final Map<String, AttributeValue> f = this.table.get(this.table.id(key));
                if (!norm(r).equals(norm(f))) {
                    this.mismatches.add(what + ": after write, DynamoDB Local " + norm(r) + ", fake " + norm(f));
                }
            }
            if (realError != null) {
                throw realError;
            }
            return result;
        }

        private static String message(final RuntimeException e) {
            return e == null ? "" : String.valueOf(e.getMessage()).split("\\(Service")[0].trim();
        }

        private static Map<String, String> norm(final Map<String, AttributeValue> item) {
            final Map<String, String> m = new TreeMap<>();
            if (item != null) {
                for (final Map.Entry<String, AttributeValue> e : item.entrySet()) {
                    final AttributeValue v = e.getValue();
                    m.put(e.getKey(), v.s() != null ? "S:" + v.s() : v.b() != null ? "B:" + v.b().asUtf8String() : v.toString());
                }
            }
            return m;
        }

        @Override
        public GetItemResponse getItem(final GetItemRequest r) {
            return both("get " + r.key(), r.key(), () -> this.real.getItem(r), () -> this.fake.getItem(r));
        }

        @Override
        public PutItemResponse putItem(final PutItemRequest r) {
            this.lastWrite = () -> putItem(r);
            return both("put " + r.conditionExpression(), this.table.keyOf(r.item()), () -> this.real.putItem(r),
                () -> this.fake.putItem(r));
        }

        @Override
        public UpdateItemResponse updateItem(final UpdateItemRequest r) {
            this.lastWrite = () -> updateItem(r);
            return both("update " + r.updateExpression() + " IF " + r.conditionExpression(), r.key(),
                () -> this.real.updateItem(r), () -> this.fake.updateItem(r));
        }

        @Override
        public DeleteItemResponse deleteItem(final DeleteItemRequest r) {
            this.lastWrite = () -> deleteItem(r);
            return both("delete IF " + r.conditionExpression(), r.key(), () -> this.real.deleteItem(r),
                () -> this.fake.deleteItem(r));
        }
    }

    private static DynamoDbClient local() {
        return DynamoDbClient.builder().endpointOverride(URI.create(ENDPOINT)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fakeAgreesWithDynamoDbLocal(final boolean sortKey) throws InterruptedException {
        final DynamoDbClient real = local();
        try {
            real.listTables();
        } catch (final SdkException e) {
            Assumptions.abort("DynamoDB Local is not running at " + ENDPOINT);
        }
        final String tableName = sortKey ? "contract_sk" : "contract";
        try {
            real.deleteTable(DeleteTableRequest.builder().tableName(tableName).build());
        } catch (final ResourceNotFoundException e) {
            // fresh
        }
        CreateDynamoDBTableOptions.CreateDynamoDBTableOptionsBuilder create = CreateDynamoDBTableOptions.builder(real,
            ProvisionedThroughput.builder().readCapacityUnits(5L).writeCapacityUnits(5L).build(), tableName)
            .withPartitionKeyName(LockSim.PK);
        if (sortKey) {
            create = create.withSortKeyName(LockSim.SK);
        }
        AmazonDynamoDBLockClient.createLockTableInDynamoDB(create.build());

        final List<String> mismatches = new ArrayList<>();
        final Map<String, Integer> outcomes = new TreeMap<>();
        final SimDynamoDb.Table table = new SimDynamoDb.Table(tableName, LockSim.PK, sortKey ? LockSim.SK : null);
        final List<AmazonDynamoDBLockClient> clients = new ArrayList<>();
        final List<Diff> diffs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            final Diff d = new Diff(real, table, mismatches, outcomes);
            final AmazonDynamoDBLockClientOptions.AmazonDynamoDBLockClientOptionsBuilder b =
                AmazonDynamoDBLockClientOptions.builder(d, tableName).withOwnerName("owner" + i).withPartitionKeyName(LockSim.PK)
                    .withLeaseDuration(LEASE).withHeartbeatPeriod(LEASE / 4).withTimeUnit(TimeUnit.MILLISECONDS)
                    .withCreateHeartbeatBackgroundThread(false);
            if (sortKey) {
                b.withSortKeyName(LockSim.SK);
            }
            diffs.add(d);
            clients.add(new AmazonDynamoDBLockClient(b.build()));
        }

        final Random random = new Random(sortKey ? 2 : 1);
        final List<LockItem> held = new ArrayList<>();
        for (int step = 0; step < 400; step++) {
            final int c = random.nextInt(2);
            final AmazonDynamoDBLockClient client = clients.get(c);
            final double op = random.nextDouble();
            try {
                if (op < 0.45 || held.isEmpty()) {
                    final AcquireLockOptions.AcquireLockOptionsBuilder o = AcquireLockOptions.builder("k" + random.nextInt(2))
                        .withTimeUnit(TimeUnit.MILLISECONDS).withRefreshPeriod(20L).withAdditionalTimeToWaitForLock(0L)
                        .withShouldSkipBlockingWait(true)
                        .withDeleteLockOnRelease(random.nextBoolean())
                        .withReplaceData(random.nextBoolean())
                        .withUpdateExistingLockRecord(random.nextBoolean())
                        .withAcquireReleasedLocksConsistently(random.nextBoolean())
                        .withAcquireOnlyIfLockAlreadyExists(random.nextDouble() < 0.1);
                    if (sortKey) {
                        o.withSortKey("s");
                    }
                    if (random.nextBoolean()) {
                        o.withData(ByteBuffer.wrap(("d" + step).getBytes(StandardCharsets.UTF_8)));
                    }
                    if (random.nextDouble() < 0.3) {
                        final Map<String, AttributeValue> extra = new HashMap<>();
                        extra.put("extra", AttributeValue.builder().s("x" + step).build());
                        o.withAdditionalAttributes(extra);
                    }
                    held.add(client.acquireLock(o.build()));
                } else if (op < 0.7) {
                    final LockItem item = held.get(random.nextInt(held.size()));
                    final double h = random.nextDouble();
                    final SendHeartbeatOptions.SendHeartbeatOptionsBuilder o = SendHeartbeatOptions.builder(item);
                    if (h < 0.3) {
                        o.withData(ByteBuffer.wrap(("hb" + step).getBytes(StandardCharsets.UTF_8)));
                    } else if (h < 0.5) {
                        o.withDeleteData(true);
                    } else if (h < 0.6) {
                        o.withLeaseDurationToEnsure(2 * LEASE).withTimeUnit(TimeUnit.MILLISECONDS);
                    }
                    clients.get(item.getOwnerName().equals("owner0") ? 0 : 1).sendHeartbeat(o.build());
                } else if (op < 0.9) {
                    final LockItem item = held.remove(random.nextInt(held.size()));
                    final boolean delete = random.nextBoolean();
                    final ReleaseLockOptions.ReleaseLockOptionsBuilder o = ReleaseLockOptions.builder(item).withDeleteLock(delete);
                    if (!delete && random.nextBoolean()) {
                        o.withData(ByteBuffer.wrap(("rel" + step).getBytes(StandardCharsets.UTF_8)));
                    }
                    clients.get(item.getOwnerName().equals("owner0") ? 0 : 1).releaseLock(o.build());
                } else if (op < 0.95) {
                    // Send the last write again, as an SDK retry of an applied attempt would.
                    try {
                        diffs.get(c).lastWrite.run();
                    } catch (final DynamoDbException e) {
                        // compared inside; the outcome itself is not the point
                    }
                } else {
                    Thread.sleep(LEASE + 30); // let leases lapse, so the next acquires take the expired-lock path
                }
            } catch (final LockNotGrantedException | LockCurrentlyUnavailableException e) {
                // expected outcomes
            }
            assertTrue(mismatches.isEmpty(), "fake and DynamoDB Local disagree at step " + step + ":\n" + String.join("\n", mismatches));
        }
        int calls = 0;
        for (final Diff d : diffs) {
            calls += d.calls;
        }
        System.out.println("contract sortKey=" + sortKey + ": " + calls + " calls agreed: " + outcomes);
        assertEquals(0, mismatches.size());
        assertTrue(calls > 300, "too few calls compared: " + calls);
        for (final String needed : new String[] {"put/ok", "put/condition-failed", "update/ok", "update/condition-failed",
            "delete/ok", "delete/condition-failed"}) {
            assertTrue(outcomes.containsKey(needed), "no " + needed + " outcome was compared: " + outcomes);
        }
    }
}
