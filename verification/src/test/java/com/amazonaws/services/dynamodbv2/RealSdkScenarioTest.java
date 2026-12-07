package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DeleteTableRequest;
import software.amazon.awssdk.services.dynamodb.model.ProvisionedThroughput;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import static com.amazonaws.services.dynamodbv2.FaultInjectingHttpClient.Fault.DROP_RESPONSE;
import static com.amazonaws.services.dynamodbv2.FaultInjectingHttpClient.Fault.E500_AFTER;
import static com.amazonaws.services.dynamodbv2.FaultInjectingHttpClient.Fault.PASS;

/**
 * The bug scenarios from bugs/, end to end on the real stack: the lock client, the real AWS SDK with its default
 * retries, faults injected at the HTTP layer (FaultInjectingHttpClient), and DynamoDB Local. Real time, short leases.
 * <p>
 * Needs DynamoDB Local on localhost:8000. Run with
 * {@code mvn test -Dtest=RealSdkScenarioTest -Dsim.groups=contract -Dsim.excludedGroups=}.
 */
@Tag("contract")
class RealSdkScenarioTest {
    private static final String ENDPOINT = System.getProperty("ddb.endpoint", "http://localhost:8000");
    private static final String TABLE = "real_sdk_scenarios";
    private static final long LEASE = 2000;

    private FaultInjectingHttpClient http0;
    private FaultInjectingHttpClient http1;
    private DynamoDbClient ddb0;
    private DynamoDbClient ddb1;
    private AmazonDynamoDBLockClient c0;
    private AmazonDynamoDBLockClient c1;

    private static DynamoDbClient ddb(final FaultInjectingHttpClient http) {
        return DynamoDbClient.builder().endpointOverride(URI.create(ENDPOINT)).region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
            .httpClient(http).build();
    }

    private static AmazonDynamoDBLockClient lockClient(final DynamoDbClient ddb, final String owner) {
        return lockClient(ddb, owner, LEASE);
    }

    private static AmazonDynamoDBLockClient lockClient(final DynamoDbClient ddb, final String owner, final long lease) {
        return new AmazonDynamoDBLockClient(AmazonDynamoDBLockClientOptions.builder(ddb, TABLE).withOwnerName(owner)
            .withPartitionKeyName(LockSim.PK).withLeaseDuration(lease).withHeartbeatPeriod(lease / 4)
            .withTimeUnit(TimeUnit.MILLISECONDS).withCreateHeartbeatBackgroundThread(false).build());
    }

    @BeforeEach
    void setUp() {
        this.http0 = new FaultInjectingHttpClient();
        this.http1 = new FaultInjectingHttpClient();
        this.ddb0 = ddb(this.http0);
        this.ddb1 = ddb(this.http1);
        try {
            this.ddb0.listTables();
        } catch (final SdkException e) {
            Assumptions.abort("DynamoDB Local is not running at " + ENDPOINT);
        }
        try {
            this.ddb0.deleteTable(DeleteTableRequest.builder().tableName(TABLE).build());
        } catch (final ResourceNotFoundException e) {
            // fresh
        }
        AmazonDynamoDBLockClient.createLockTableInDynamoDB(CreateDynamoDBTableOptions.builder(this.ddb0,
            ProvisionedThroughput.builder().readCapacityUnits(5L).writeCapacityUnits(5L).build(), TABLE)
            .withPartitionKeyName(LockSim.PK).build());
        this.c0 = lockClient(this.ddb0, "owner0");
        this.c1 = lockClient(this.ddb1, "owner1");
    }

    @AfterEach
    void tearDown() throws Exception {
        this.c0.close();
        this.c1.close();
        this.ddb0.close();
        this.ddb1.close();
    }

    private static AcquireLockOptions.AcquireLockOptionsBuilder options() {
        return AcquireLockOptions.builder("k").withTimeUnit(TimeUnit.MILLISECONDS).withRefreshPeriod(100L)
            .withAdditionalTimeToWaitForLock(0L);
    }

    private static FaultInjectingHttpClient.Fault[] times(final int n, final FaultInjectingHttpClient.Fault f) {
        final FaultInjectingHttpClient.Fault[] a = new FaultInjectingHttpClient.Fault[n];
        java.util.Arrays.fill(a, f);
        return a;
    }

    /** bugs/retried-write-reports-lost-lock.md: the acquire's applied put is retried and fails its condition. */
    @Test
    void aRetriedAcquireThatAlreadyAppliedGetsTheLock() throws Exception {
        this.http0.script(PASS, DROP_RESPONSE); // read, then the put: applied, answer lost; the SDK retries
        final Optional<LockItem> got = this.c0.tryAcquireLock(options().build());
        assertTrue(got.isPresent(), "acquire failed although its write took the lock; attempts " + this.http0.attempts());
    }

    /** bugs/retried-write-reports-lost-lock.md: the heartbeat's applied update is retried and fails its condition. */
    @Test
    void aRetriedHeartbeatThatAlreadyAppliedKeepsTheLock() throws Exception {
        final LockItem held = this.c0.acquireLock(options().build());
        this.http0.script(DROP_RESPONSE);
        this.c0.sendHeartbeat(held);
        assertTrue(this.c0.hasLock("k", Optional.empty()), "dropped a held lock; attempts " + this.http0.attempts());
    }

    /** bugs/failed-release-leaves-handle-live.md: every attempt of the release is applied and answered 500. */
    @Test
    void aReleaseThatFailsAfterItWasAppliedExpiresTheHandle() throws Exception {
        // A long lease: the SDK's backoff over its 9 attempts takes seconds, and the handle must not expire on its own.
        final AmazonDynamoDBLockClient longLease = lockClient(this.ddb0, "owner0", 60_000);
        final LockItem held = longLease.acquireLock(options().withDeleteLockOnRelease(false).build());
        this.http0.script(times(20, E500_AFTER));
        assertThrows(AwsServiceException.class,
            () -> longLease.releaseLock(ReleaseLockOptions.builder(held).withDeleteLock(false).build()));
        this.http0.clearScript();
        assertTrue(this.c1.tryAcquireLock(options().build()).isPresent(), "the release took effect, so the lock is free");
        assertTrue(held.isExpired(), "two live handles: the failed release left the old one live");
    }

    /** bugs/release-returns-false-after-retried-delete.md: the delete's applied attempt is retried. */
    @Test
    void aRetriedDeleteReleaseReturnsTrue() throws Exception {
        final LockItem held = this.c0.acquireLock(options().build());
        // Two applied attempts with lost answers, then one answered. Before the fix the release was a single delete,
        // and its retries failed their condition; now the first write is an idempotent update.
        this.http0.script(DROP_RESPONSE, DROP_RESPONSE);
        assertTrue(this.c0.releaseLock(ReleaseLockOptions.builder(held).withDeleteLock(true).build()),
            "releaseLock said someone else had the lock; attempts " + this.http0.attempts());
        assertTrue(this.c1.tryAcquireLock(options().build()).isPresent());
    }

    /** bugs/shorter-heartbeat-lease-overlap.md: a shorter-lease heartbeat is applied and every answer is lost. */
    @Test
    void aShorterHeartbeatWithLostAnswersShortensTheHandle() throws Exception {
        final LockItem held = this.c0.acquireLock(options().build());
        this.c0.sendHeartbeat(SendHeartbeatOptions.builder(held).withLeaseDurationToEnsure(5 * LEASE)
            .withTimeUnit(TimeUnit.MILLISECONDS).build());
        this.http0.script(times(20, DROP_RESPONSE));
        assertThrows(SdkClientException.class, () -> this.c0.sendHeartbeat(held));
        this.http0.clearScript();
        final LockItem taken = this.c1.acquireLock(options().withAdditionalTimeToWaitForLock(3 * LEASE).build());
        assertFalse(taken.isExpired());
        assertTrue(held.isExpired(), "P1: two live handles; the holder still trusts the longer lease");
    }
}
