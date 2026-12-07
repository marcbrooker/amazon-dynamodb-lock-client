package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/**
 * Tests the fake's model of the AWS SDK's retries against the real SDK.
 * <p>
 * The real side is the AWS SDK (default retry settings) with {@link FaultInjectingHttpClient} under it and DynamoDB
 * Local behind that. The fake side is {@link SimDynamoDb} with the same faults scripted per attempt, and the attempt
 * limit the real SDK turns out to use. For each fault script and each kind of request the client sends, both sides
 * must agree on: how many attempts were made, what the caller finally saw (success, condition failure, throttling,
 * 500, 503, client error), and whether the write took effect.
 * <p>
 * Needs DynamoDB Local on localhost:8000 (see FakeContractTest). Run with
 * {@code mvn test -Dtest=SdkRetryContractTest -Dsim.groups=contract -Dsim.excludedGroups=}.
 */
@Tag("contract")
class SdkRetryContractTest {
    private static final String ENDPOINT = System.getProperty("ddb.endpoint", "http://localhost:8000");
    private static final String TABLE = "retry_contract";
    private static final FaultInjectingHttpClient HTTP = new FaultInjectingHttpClient();
    private static DynamoDbClient real;
    private static int realMaxAttempts;

    private static FaultInjectingHttpClient.Fault realFault(final SimDynamoDb.Fault f) {
        return FaultInjectingHttpClient.Fault.valueOf(f == SimDynamoDb.Fault.NONE ? "PASS" : f.name());
    }

    /*
     * A new SDK client: each has its own retry quota (a token bucket shared by all calls on the client), which the
     * fake does not model. A fresh client per case makes the attempt counts depend only on the faults.
     */
    private static DynamoDbClient newClient() {
        return DynamoDbClient.builder().endpointOverride(URI.create(ENDPOINT)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
            .httpClient(HTTP).build();
    }

    @BeforeAll
    static void setUp() {
        real = newClient();
        try {
            real.listTables();
        } catch (final SdkException e) {
            Assumptions.abort("DynamoDB Local is not running at " + ENDPOINT);
        }
        try {
            real.deleteTable(DeleteTableRequest.builder().tableName(TABLE).build());
        } catch (final ResourceNotFoundException e) {
            // fresh
        }
        AmazonDynamoDBLockClient.createLockTableInDynamoDB(CreateDynamoDBTableOptions.builder(real,
            ProvisionedThroughput.builder().readCapacityUnits(5L).writeCapacityUnits(5L).build(), TABLE)
            .withPartitionKeyName(LockSim.PK).build());
        // How many attempts does the SDK make by default? Lose every request and count.
        HTTP.clearAttempts();
        HTTP.script(Collections.nCopies(50, FaultInjectingHttpClient.Fault.DROP_REQUEST).toArray(new FaultInjectingHttpClient.Fault[0]));
        try {
            real.getItem(get("probe"));
        } catch (final SdkClientException expected) {
            // all attempts lost
        }
        realMaxAttempts = HTTP.attempts().size();
        HTTP.clearScript();
        System.out.println("real SDK default attempts for DynamoDB: " + realMaxAttempts);
    }

    @AfterAll
    static void tearDown() {
        if (real != null) {
            real.close();
        }
    }

    private static Map<String, AttributeValue> key(final String k) {
        return Collections.singletonMap(LockSim.PK, AttributeValue.builder().s(k).build());
    }

    private static GetItemRequest get(final String k) {
        return GetItemRequest.builder().tableName(TABLE).key(key(k)).consistentRead(true).build();
    }

    /** One of the request shapes the lock client sends, against a key prepared for it. */
    private static final class Op {
        final String name;
        final boolean itemBefore;              // does the key hold an item (rvn "old") before the request?
        final Function<DynamoDbClient, Object> call;

        Op(final String name, final boolean itemBefore, final Function<DynamoDbClient, Object> call) {
            this.name = name;
            this.itemBefore = itemBefore;
            this.call = call;
        }
    }

    private static Map<String, AttributeValue> item(final String k, final String rvn) {
        final Map<String, AttributeValue> i = new HashMap<>(key(k));
        i.put("ownerName", AttributeValue.builder().s("me").build());
        i.put("recordVersionNumber", AttributeValue.builder().s(rvn).build());
        i.put("leaseDuration", AttributeValue.builder().s("1000").build());
        return i;
    }

    private static List<Op> ops(final String k) {
        final Map<String, String> names = new HashMap<>();
        names.put("#pk", LockSim.PK);
        names.put("#rvn", "recordVersionNumber");
        names.put("#on", "ownerName");
        final Map<String, AttributeValue> values = new HashMap<>();
        values.put(":rvn", AttributeValue.builder().s("old").build());
        values.put(":on", AttributeValue.builder().s("me").build());
        final Map<String, String> hbNames = new HashMap<>(names);
        hbNames.put("#ld", "leaseDuration");
        final Map<String, AttributeValue> hbValues = new HashMap<>(values);
        hbValues.put(":newRvn", AttributeValue.builder().s("new").build());
        hbValues.put(":ld", AttributeValue.builder().s("1000").build());
        final Map<String, String> relNames = new HashMap<>(names);
        relNames.put("#ir", "isReleased");
        final Map<String, AttributeValue> relValues = new HashMap<>(values);
        relValues.put(":ir", AttributeValue.builder().s("1").build());
        final List<Op> ops = new ArrayList<>();
        ops.add(new Op("read", true, c -> c.getItem(get(k))));
        ops.add(new Op("acquire-new", false, c -> c.putItem(PutItemRequest.builder().tableName(TABLE).item(item(k, "new"))
            .conditionExpression("attribute_not_exists(#pk)").expressionAttributeNames(Collections.singletonMap("#pk", LockSim.PK))
            .build())));
        ops.add(new Op("acquire-expired", true, c -> c.putItem(PutItemRequest.builder().tableName(TABLE).item(item(k, "new"))
            .conditionExpression("attribute_exists(#pk) AND #rvn = :rvn")
            .expressionAttributeNames(Map.of("#pk", LockSim.PK, "#rvn", "recordVersionNumber"))
            .expressionAttributeValues(Map.of(":rvn", AttributeValue.builder().s("old").build())).build())));
        ops.add(new Op("heartbeat", true, c -> c.updateItem(UpdateItemRequest.builder().tableName(TABLE).key(key(k))
            .updateExpression("SET #ld = :ld, #rvn = :newRvn")
            .conditionExpression("attribute_exists(#pk) AND #rvn = :rvn AND #on = :on")
            .expressionAttributeNames(hbNames).expressionAttributeValues(hbValues).build())));
        ops.add(new Op("release-update", true, c -> c.updateItem(UpdateItemRequest.builder().tableName(TABLE).key(key(k))
            .updateExpression("SET #ir = :ir")
            .conditionExpression("attribute_exists(#pk) AND #rvn = :rvn AND #on = :on")
            .expressionAttributeNames(relNames).expressionAttributeValues(relValues).build())));
        ops.add(new Op("release-delete", true, c -> c.deleteItem(DeleteItemRequest.builder().tableName(TABLE).key(key(k))
            .conditionExpression("attribute_exists(#pk) AND #rvn = :rvn AND #on = :on")
            .expressionAttributeNames(names).expressionAttributeValues(values).build())));
        return ops;
    }

    /** What the caller saw, plus what the table holds afterwards. */
    private static String outcome(final Object result, final RuntimeException e) {
        if (e == null) {
            return "ok";
        }
        if (e instanceof ConditionalCheckFailedException) {
            return "condition-failed";
        }
        if (e instanceof ProvisionedThroughputExceededException) {
            return "throttled";
        }
        if (e instanceof AwsServiceException) {
            return "service-error-" + ((AwsServiceException) e).statusCode();
        }
        if (e instanceof SdkClientException) {
            return "client-error";
        }
        return "other:" + e.getClass().getSimpleName();
    }

    private static String state(final Map<String, AttributeValue> item) {
        if (item == null || item.isEmpty()) {
            return "absent";
        }
        return item.get("recordVersionNumber").s() + (item.containsKey("isReleased") ? "+released" : "");
    }

    private static String runReal(final Op op, final String k, final List<SimDynamoDb.Fault> script) {
        real.deleteItem(DeleteItemRequest.builder().tableName(TABLE).key(key(k)).build());
        if (op.itemBefore) {
            real.putItem(PutItemRequest.builder().tableName(TABLE).item(item(k, "old")).build());
        }
        HTTP.clearAttempts();
        HTTP.script(script.stream().map(SdkRetryContractTest::realFault).toArray(FaultInjectingHttpClient.Fault[]::new));
        Object result = null;
        RuntimeException error = null;
        try (DynamoDbClient fresh = newClient()) {
            result = op.call.apply(fresh);
        } catch (final RuntimeException e) {
            error = e;
        }
        final int attempts = HTTP.attempts().size();
        HTTP.clearScript();
        return outcome(result, error) + " after " + attempts + " attempts, item " + state(real.getItem(get(k)).item());
    }

    private static String runFake(final Op op, final String k, final List<SimDynamoDb.Fault> script) {
        final String[] out = new String[1];
        SimHarness.run(h -> {
            final SimDynamoDb.Faults f = SimDynamoDb.Faults.calm();
            f.maxAttempts = realMaxAttempts;
            final SimDynamoDb.Table table = new SimDynamoDb.Table(TABLE, LockSim.PK, null);
            final SimDynamoDb fake = new SimDynamoDb(h.world, table, "fake", f);
            if (op.itemBefore) {
                new SimDynamoDb(table).putItem(PutItemRequest.builder().tableName(TABLE).item(item(k, "old")).build());
            }
            fake.script(script.toArray(new SimDynamoDb.Fault[0]));
            Object result = null;
            RuntimeException error = null;
            final long before = fake.attempts;
            try {
                result = op.call.apply(fake);
            } catch (final RuntimeException e) {
                error = e;
            }
            out[0] = outcome(result, error) + " after " + (fake.attempts - before) + " attempts, item "
                + state(table.get(table.id(key(k))));
        });
        return out[0];
    }

    @Test
    void theFakeRetriesLikeTheSdk() {
        final List<List<SimDynamoDb.Fault>> scripts = new ArrayList<>();
        for (final SimDynamoDb.Fault f : new SimDynamoDb.Fault[] {SimDynamoDb.Fault.DROP_REQUEST, SimDynamoDb.Fault.DROP_RESPONSE,
            SimDynamoDb.Fault.THROTTLE, SimDynamoDb.Fault.E500_BEFORE, SimDynamoDb.Fault.E500_AFTER, SimDynamoDb.Fault.E503}) {
            scripts.add(List.of(f));                                             // one fault, then success
            scripts.add(Collections.nCopies(realMaxAttempts, f));                // every attempt fails
            scripts.add(List.of(f, SimDynamoDb.Fault.DROP_RESPONSE));            // a fault, then an applied attempt lost
        }
        scripts.add(List.of());                                                  // no fault
        final List<String> mismatches = new ArrayList<>();
        int compared = 0;
        for (final List<SimDynamoDb.Fault> script : scripts) {
            for (final Op op : ops("k")) {
                final String r = runReal(op, "k", script);
                final String f = runFake(op, "k", script);
                compared++;
                final String line = String.format("%-16s %-48s real: %-50s fake: %s", op.name, script, r, f);
                System.out.println(line);
                if (!r.equals(f)) {
                    mismatches.add(line);
                }
            }
        }
        assertTrue(compared > 100, "too few comparisons: " + compared);
        assertEquals(0, mismatches.size(), "the fake and the real SDK disagree:\n" + String.join("\n", mismatches));
    }
}
