/*
 * Copyright 2019 Amazon.com, Inc. or its affiliates.
 * Licensed under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.amazonaws.services.dynamodbv2;

import com.amazonaws.services.dynamodbv2.model.LockNotGrantedException;
import com.amazonaws.services.dynamodbv2.model.SessionMonitorNotSetException;
import java.io.Closeable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * A lock that has been successfully acquired. Provides APIs for releasing, heartbeating, and extending the lock.
 *
 * @author <a href="mailto:slutsker@amazon.com">Sasha Slutsker</a>
 */
public class LockItem implements Closeable {
    private final AmazonDynamoDBLockClient client;
    private final String partitionKey;
    private final Optional<String> sortKey;

    private Optional<ByteBuffer> data;
    private final String ownerName;
    private final boolean deleteLockItemOnClose;

    // This can change when a locally-held lock is released. It is volatile so other threads holding the same
    // LockItem reference (for example, a manual heartbeat or ensure caller) observe that release without requiring
    // every read path to synchronize on the LockItem monitor.
    private volatile boolean isReleased;
    // Set when releaseLock is called on this item. From then on the client no longer maintains the lock through this
    // item, even if the release failed, so the item counts as expired. Unlike isReleased, it does not stop a session
    // monitor that is still running.
    private volatile boolean relinquished;
    /* When the lease started and how long it is, swapped as one value so that a reader never sees half an update. */
    private static final class Lease {
        final long lookupTime;
        final long duration;

        Lease(final long lookupTime, final long duration) {
            this.lookupTime = lookupTime;
            this.duration = duration;
        }
    }

    private final java.util.concurrent.atomic.AtomicReference<Lease> lease;
    private final StringBuffer recordVersionNumber;
    private final Map<String, AttributeValue> additionalAttributes;

    private final Optional<SessionMonitor> sessionMonitor;
    /* The thread running this acquisition's session monitor, if any. Set by the lock client. */
    private volatile Thread sessionMonitorThread;

    /**
     * Creates a lock item representing a given key. This constructor should
     * only be called by the lock client -- the caller should use the version of
     * LockItem returned by {@code acquireLock}. In order to enforce this, it is
     * package-private.
     *
     * @param client                        The AmazonDynamoDBLockClient object associated with this lock
     * @param partitionKey                  The key representing the lock
     * @param sortKey                       The sort key, if the DynamoDB table supports sort keys (or
     *                                      Optional.absent otherwise)
     * @param data                          The data stored in the lock (can be null)
     * @param deleteLockItemOnClose         Whether or not to delete the lock item when releasing it
     * @param ownerName                     The owner associated with the lock
     * @param leaseDuration                 How long the lease for the lock is (in milliseconds)
     * @param lastUpdatedTimeInMilliseconds How recently the lock was updated (in milliseconds)
     * @param recordVersionNumber           The current record version number of the lock -- this is
     *                                      globally unique and changes each time the lock is updated
     * @param isReleased                    Whether the item in DynamoDB is marked as released, but still
     *                                      exists in the table
     * @param sessionMonitor                Optionally, the SessionMonitor object with which to associate
     *                                      the lock
     * @param additionalAttributes          Additional attributes that can optionally be stored alongside
     *                                      the lock
     */
    LockItem(final AmazonDynamoDBLockClient client, final String partitionKey, final Optional<String> sortKey, final Optional<ByteBuffer> data, final boolean deleteLockItemOnClose,
        final String ownerName, final long leaseDuration, final long lastUpdatedTimeInMilliseconds, final String recordVersionNumber, final boolean isReleased,
        final Optional<SessionMonitor> sessionMonitor, final Map<String, AttributeValue> additionalAttributes) {
        Objects.requireNonNull(partitionKey, "Cannot create a lock with a null key");
        Objects.requireNonNull(ownerName, "Cannot create a lock with a null owner");
        Objects.requireNonNull(sortKey, "Cannot create a lock with a null sortKey (use Optional.empty())");
        Objects.requireNonNull(data, "Cannot create a lock with a null data (use Optional.empty())");
        this.client = client;
        this.partitionKey = partitionKey;
        this.sortKey = sortKey;
        this.data = data;
        this.ownerName = ownerName;
        this.deleteLockItemOnClose = deleteLockItemOnClose;

        this.lease = new java.util.concurrent.atomic.AtomicReference<>(new Lease(lastUpdatedTimeInMilliseconds, leaseDuration));
        this.recordVersionNumber = new StringBuffer(recordVersionNumber);
        this.isReleased = isReleased;
        this.sessionMonitor = sessionMonitor;
        this.additionalAttributes = additionalAttributes;
    }

    /**
     * Returns the key associated with this lock, which is unique for every lock (unless the lock has a sort key, in which case
     * key + sortKey is unique.)
     *
     * @return The key identifying the lock.
     */
    public String getPartitionKey() {
        return this.partitionKey;
    }

    /**
     * Returns the sort key associated with the lock, if there is one.
     *
     * @return The sort key for the lock.
     */
    public Optional<String> getSortKey() {
        return this.sortKey;
    }

    /**
     * @return Returns the data associated with the lock, which is optional.
     */
    public Optional<ByteBuffer> getData() {
        return this.data;
    }

    /**
     * Returns the additional attributes that can optionally be stored alongside the lock.
     *
     * @return The additional attributes that can optionally be stored alongside the lock.
     */
    public Map<String, AttributeValue> getAdditionalAttributes() {
        return this.additionalAttributes;
    }


    /**
     * Returns the name of the owner that owns this lock.
     *
     * @return The owner name
     */
    public String getOwnerName() {
        return this.ownerName;
    }

    /**
     * Returns the last time this lock was updated. Note that this will use LockClientUtils.millisecondTime() so it does not represent
     * an actual absolute time.
     *
     * @return The last time this lock was updated
     */
    public long getLookupTime() {
        return this.lease.get().lookupTime;
    }

    /**
     * Returns the current record version number of the lock in DynamoDB. This is what tells the lock client when the lock is
     * stale.
     *
     * @return The current record version number
     */
    public String getRecordVersionNumber() {
        return this.recordVersionNumber.toString();
    }

    /**
     * Returns the amount of time that the client has this lock for, which can be kept up to date by calling
     * {@code sendHeartbeat}.
     *
     * @return the lease duration of this lock item
     */
    public long getLeaseDuration() {
        return this.lease.get().duration;
    }

    /**
     * Returns a boolean indicating whether the lock should be deleted from DynamoDB after release.
     *
     * @return true if the lock should be deleted, false if it should not.
     */
    public boolean getDeleteLockItemOnClose() {
        return this.deleteLockItemOnClose;
    }

    /**
     * Releases the lock for others to use.
     */
    @Override
    public void close() {
        this.client.releaseLock(this);
    }

    /**
     * Returns a string representation of this lock.
     */
    @Override
    public String toString() {
        String dataString = this.data
            .map(byteBuffer -> {
                /* Copy via a read-only duplicate: the buffer may be read-only (no array() access) and may have a non-zero
                 * position/offset, so reading the backing array directly would fail or return the wrong bytes. */
                final ByteBuffer readOnlyBuffer = byteBuffer.asReadOnlyBuffer();
                final byte[] bytes = new byte[readOnlyBuffer.remaining()];
                readOnlyBuffer.get(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            })
            .orElse("");
        return String
            .format("LockItem{Partition Key=%s, Sort Key=%s, Owner Name=%s, Lookup Time=%d, Lease Duration=%d, "
                    + "Record Version Number=%s, Delete On Close=%s, Data=%s, Is Released=%s}",
                this.partitionKey, this.sortKey, this.ownerName, this.lease.get().lookupTime, this.lease.get().duration, this.recordVersionNumber, this.deleteLockItemOnClose,
                dataString, this.isReleased);
    }

    /**
     * Hash code of just the (key, sortKey, ownerName) as that is what uniquely identifies this lock.
     */
    @Override
    public int hashCode() {
        return Objects.hash(this.partitionKey, this.sortKey, this.ownerName);
    }

    /**
     * Returns if two locks have the same (key, sortKey, ownerName)
     */
    @Override
    public boolean equals(final Object other) {
        if (other == null || !(other instanceof LockItem)) {
            return false;
        }

        final LockItem otherLockItem = (LockItem) other;
        /* key, sortKey and ownerName should never be null due to a preconditions check */
        return this.partitionKey.equals(otherLockItem.getPartitionKey()) && this.sortKey.equals(otherLockItem.getSortKey())
            && this.ownerName.equals(otherLockItem.getOwnerName());
    }

    /**
     * Returns whether or not the lock is expired, based on the lease duration and when the last heartbeat was sent.
     *
     * @return True if the lock is expired, false otherwise
     */
    public boolean isExpired() {
        if (this.isReleased || this.relinquished) {
            return true;
        }
        final Lease l = this.lease.get();
        return this.now() - l.lookupTime > l.duration;
    }

    /**
     * Returns whether or not the lock was marked as released when loaded from DynamoDB. Does not consider expiration time.
     *
     * @return True if the lock was marked as released when loaded from DynamoDB
     */
    boolean isReleased() {
        return this.isReleased;
    }

    void markReleased() {
        this.isReleased = true;
    }

    /* A heartbeat whose call failed but which may have been applied. */
    private static final class UnansweredHeartbeat {
        final String recordVersionNumber;
        final long sendTime;
        final long leaseDuration;
        final boolean setsData;
        final ByteBuffer data;

        UnansweredHeartbeat(final String recordVersionNumber, final long sendTime, final long leaseDuration,
            final boolean setsData, final ByteBuffer data) {
            this.recordVersionNumber = recordVersionNumber;
            this.sendTime = sendTime;
            this.leaseDuration = leaseDuration;
            this.setsData = setsData;
            this.data = data;
        }
    }

    /* Heartbeats sent since the last one known to have succeeded whose calls failed. Guarded by this item. */
    private final java.util.List<UnansweredHeartbeat> unansweredHeartbeats = new java.util.ArrayList<>();

    synchronized void addUnansweredHeartbeat(final String recordVersionNumber, final long sendTime, final long leaseDuration,
        final boolean setsData, final ByteBuffer data) {
        this.unansweredHeartbeats.add(new UnansweredHeartbeat(recordVersionNumber, sendTime, leaseDuration, setsData, data));
    }

    synchronized void clearUnansweredHeartbeats() {
        this.unansweredHeartbeats.clear();
    }

    /*
     * If one of the failed heartbeats wrote this record version number, take on what it wrote (RVN, lease counted from
     * its send time, data) and return true. All of them carried this item's RVN as their condition, so at most one of
     * them can have been applied.
     */
    synchronized boolean adoptUnansweredHeartbeat(final String recordVersionNumber) {
        for (final UnansweredHeartbeat h : this.unansweredHeartbeats) {
            if (h.recordVersionNumber.equals(recordVersionNumber)) {
                this.unansweredHeartbeats.clear();
                updateRecordVersionNumber(h.recordVersionNumber, h.sendTime, h.leaseDuration);
                if (h.setsData) {
                    updateData(h.data);
                }
                return true;
            }
        }
        return false;
    }

    /*
     * Makes this item expire no later than the given time (on the owning client's clock). Never extends it.
     */
    void shortenExpiryTo(final long latestExpiry) {
        this.lease.updateAndGet(l -> latestExpiry < l.lookupTime + l.duration ? new Lease(l.lookupTime, latestExpiry - l.lookupTime) : l);
    }

    void relinquish() {
        this.relinquished = true;
    }

    boolean isRelinquished() {
        return this.relinquished;
    }

    /**
     * Sends a heartbeat to indicate that the given lock is still being worked on. If using
     * {@code createHeartbeatBackgroundThread}=true when setting up this object, then this method is unnecessary, because the
     * background thread will be periodically calling it and sending heartbeats. However, if
     * {@code createHeartbeatBackgroundThread}=false, then this method must be called to instruct DynamoDB that the lock should
     * not be expired.
     * <p>
     * This is equivalent to calling lockClient.sendHeartbeat(lockItem)
     */
    public void sendHeartBeat() {
        this.client.sendHeartbeat(this);
    }

    /**
     * <p>
     * Ensures that this owner has the lock for a specified period of time. If the lock will expire in less than the amount of
     * time passed in, then this method will set the {@code leaseDuration} to that value and send a heartbeat, such that the lock
     * will expire no sooner than after {@code leaseDuration} elapses. Otherwise, this method will do nothing.
     * </p>
     * <p>
     * This method is not required if using heartbeats, because the client could simply call {@code isExpired} before every
     * operation to ensure that it still has the lock. However, it is possible for the client to instead call this method before
     * executing every operation if they all require different lengths of time, and the client wants to ensure it always has
     * enough time.
     * </p>
     * <p>
     * This method will throw a {@code LockNotGrantedException} if it does not currently hold the lock.
     * </p>
     *
     * @param leaseDurationToEnsure The amount of time to ensure that the lease is granted for
     * @param timeUnit              The time unit for the leaseDuration
     */
    public void ensure(final long leaseDurationToEnsure, final TimeUnit timeUnit) {
        Objects.requireNonNull(timeUnit, "TimeUnit cannot be null");
        if (this.isReleased || this.relinquished) {
            throw new LockNotGrantedException("Lock is released");
        }
        final long leaseDurationToEnsureInMilliseconds = timeUnit.toMillis(leaseDurationToEnsure);
        final Lease l = this.lease.get();
        if (l.duration - (this.now() - l.lookupTime) <= leaseDurationToEnsureInMilliseconds) {
            this.client.sendHeartbeat(SendHeartbeatOptions.builder(this).withLeaseDurationToEnsure(leaseDurationToEnsure).withTimeUnit(timeUnit).build());
        }
    }

    void setSessionMonitorThread(final Thread thread) {
        this.sessionMonitorThread = thread;
    }

    Thread getSessionMonitorThread() {
        return this.sessionMonitorThread;
    }

    /*
     * The current time on the owning client's clock. A mocked client has no clock, so fall back to the system clock.
     */
    private long now() {
        final LockClock clock = this.client == null ? null : this.client.clock;
        return (clock == null ? LockClock.SYSTEM : clock).millisecondTime();
    }

    /*
     * Updates the record version number of the lock. This method is package private -- it should only be called by the lock
     * client.
     */
    void updateRecordVersionNumber(final String recordVersionNumber, final long lastUpdateOfLock, final long leaseDurationToEnsureInMilliseconds) {
        /* Clear before appending: replace(0, newValue.length(), newValue) is wrong when the new value is shorter than the
         * old one (e.g. clearing the RVN with ""), as it leaves the old value's trailing characters in place. */
        this.recordVersionNumber.setLength(0);
        this.recordVersionNumber.append(recordVersionNumber);
        this.lease.set(new Lease(lastUpdateOfLock, leaseDurationToEnsureInMilliseconds));
    }

    /*
     * Updates the data of the lock. This method is package private -- it should only be called by the lock
     * client.
     */
    void updateData(ByteBuffer byteBuffer) {
        this.data = Optional.ofNullable(byteBuffer);
    }

    /**
     * Updates the last updated time of the lock.
     *
     * @param lastUpdateOfLock - Time to update the lock with
     */
    public void updateLookUpTime(final long lastUpdateOfLock) {
        this.lease.updateAndGet(l -> new Lease(lastUpdateOfLock, l.duration));
    }

    /*
     * Returns the unique identifier for the lock so it can be stored in a HashMap under that key
     */
    String getUniqueIdentifier() {
        return uniqueIdentifier(this.partitionKey, this.sortKey);
    }

    static String uniqueIdentifier(final String partitionKey, final Optional<String> sortKey) {
        return "pk:" + partitionKey.length() + ":" + partitionKey
            + "|sk:" + sortKey.map(sk -> sk.length() + ":" + sk).orElse("null");
    }

    /**
     * Returns whether or not the lock is entering the "danger zone" time
     * period.
     *
     * @return <code>true</code> if the lock has been released or the lock's
     * lease has entered the "danger zone" * <code>false</code> if the
     * lock has not been released and the lock has not yet entered the
     * "danger zone"
     * @throws SessionMonitorNotSetException when the SessionMonitor is not set
     * @throws IllegalStateException         when the lock is already released
     */
    public boolean amIAboutToExpire() {
        return this.millisecondsUntilDangerZoneEntered() <= 0;
    }

    /**
     * Returns the amount of time left before the lock enters the "danger zone"
     *
     * @return number of milliseconds before the lock enters the "danger zone"
     * if no heartbeats are sent for it, may be negative if it has
     * already passed
     * @throws SessionMonitorNotSetException when the SessionMonitor is not set
     * @throws IllegalStateException         when the lock is already released
     */
    long millisecondsUntilDangerZoneEntered() {
        if (!this.sessionMonitor.isPresent()) {
            throw new SessionMonitorNotSetException("SessionMonitor is not set");
        }
        if (this.isReleased) {
            throw new IllegalStateException("Lock is already released");
        }
        // A heartbeat can store a lease shorter than the monitor's safe time; the lock is then lost before the
        // danger zone. Enter it no later than the lease's end, so the callback still warns.
        final Lease l = this.lease.get();
        final long untilDangerFromLease = this.sessionMonitor.get().millisecondsUntilLeaseEntersDangerZone(l.lookupTime, this.now());
        final long untilExpiry = l.lookupTime + l.duration - this.now();
        return Math.min(untilDangerFromLease, untilExpiry);
    }

    /**
     * Returns whether or not the lock has a SessionMonitor instance.
     *
     * @return <code>true</code> if the session monitor is set otherwise
     * <code>false</code>
     */
    boolean hasSessionMonitor() {
        return this.sessionMonitor.isPresent();
    }

    /**
     * Returns whether or not the lock's SessionMonitor has a callback
     *
     * @return <code>true</code> if the SessionMonitor has a callback, otherwise
     * <code>false</code>
     * @throws SessionMonitorNotSetException when the SessionMonitor is not set
     */
    boolean hasCallback() {
        if (!this.sessionMonitor.isPresent()) {
            throw new SessionMonitorNotSetException("SessionMonitor is not set");
        }
        return this.sessionMonitor.get().hasCallback();
    }

    /**
     * Calls runCallback() on the SessionMonitor object after checking the
     * SessionMonitor's existence.
     *
     * @throws SessionMonitorNotSetException if session monitor is not set
     */
    void runSessionMonitor() {
        if (!this.sessionMonitor.isPresent()) {
            throw new SessionMonitorNotSetException("Can't run callback without first setting SessionMonitor");
        }
        if (this.client == null) {
            this.sessionMonitor.get().runCallback();
        } else {
            this.sessionMonitor.get().runCallback(this.client.threadFactoryFor(getUniqueIdentifier() + "-sessionCallback"));
        }
    }
}
