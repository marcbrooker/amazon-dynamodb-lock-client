/*
 * Copyright 2026 Amazon.com, Inc. or its affiliates.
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

import com.amazonaws.services.dynamodbv2.util.LockClientUtils;

/**
 * The lock client's source of time. Every time the client reads and every wait it makes goes through one of these,
 * so a test can run the client on simulated time.
 * <p>
 * Package-private on purpose: it is a test seam, not public API. The default, {@link #SYSTEM}, reads
 * {@link LockClientUtils#millisecondTime()} and sleeps with {@link Thread#sleep(long)}, which is what the client
 * always did.
 */
interface LockClock {
    /**
     * @return a monotonic time in milliseconds. Only differences between two values are meaningful.
     */
    long millisecondTime();

    /**
     * Waits for the given number of milliseconds.
     *
     * @param milliseconds how long to wait; zero or less returns at once
     * @throws InterruptedException if the waiting thread is interrupted
     */
    void sleep(long milliseconds) throws InterruptedException;

    LockClock SYSTEM = new LockClock() {
        @Override
        public long millisecondTime() {
            return LockClientUtils.INSTANCE.millisecondTime();
        }

        @Override
        public void sleep(final long milliseconds) throws InterruptedException {
            Thread.sleep(milliseconds);
        }
    };
}
