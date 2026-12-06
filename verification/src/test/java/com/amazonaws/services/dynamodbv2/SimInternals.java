package com.amazonaws.services.dynamodbv2;

import java.lang.reflect.Field;
import java.util.Map;

/** Read-only peeks into the client's private state, for the oracle. */
final class SimInternals {
    private SimInternals() {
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
