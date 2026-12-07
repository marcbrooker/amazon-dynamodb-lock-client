package com.amazonaws.services.dynamodbv2;

import java.lang.reflect.Field;
import java.util.Map;

/** Read-only peeks into the client's private state, for the oracle. */
final class SimInternals {
    private SimInternals() {
    }

    private static Object field(final AmazonDynamoDBLockClient client, final String name) {
        try {
            final Field f = AmazonDynamoDBLockClient.class.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(client);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** How many locks the client is heartbeating. */
    static int lockCount(final AmazonDynamoDBLockClient client) {
        return ((Map<?, ?>) field(client, "locks")).size();
    }

    /** The ids of the locks the client is heartbeating. */
    static String lockIds(final AmazonDynamoDBLockClient client) {
        return ((Map<?, ?>) field(client, "locks")).keySet().toString();
    }

    /** How many session monitor threads the client has registered. */
    static int monitorCount(final AmazonDynamoDBLockClient client) {
        return ((Map<?, ?>) field(client, "sessionMonitors")).size();
    }

    /** Whether the client's background heartbeat thread exists and is alive. */
    static boolean heartbeatThreadAlive(final AmazonDynamoDBLockClient client) {
        final java.util.Optional<?> t = (java.util.Optional<?>) field(client, "backgroundThread");
        return t.isPresent() && ((Thread) t.get()).isAlive();
    }

    /** The LockItem the client is heartbeating for this lock, or null. */
    @SuppressWarnings("unchecked")
    static LockItem heldLock(final AmazonDynamoDBLockClient client, final String uniqueIdentifier) {
        try {
            final Field f = AmazonDynamoDBLockClient.class.getDeclaredField("locks");
            f.setAccessible(true);
            return ((Map<String, LockItem>) f.get(client)).get(uniqueIdentifier);
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
