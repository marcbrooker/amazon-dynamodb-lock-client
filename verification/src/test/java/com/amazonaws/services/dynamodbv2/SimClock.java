package com.amazonaws.services.dynamodbv2;

/**
 * One client's clock in a {@link SimWorld}. It reads {@code offset + rate * globalTime}, so clients can disagree about
 * the time (offset, which the protocol tolerates) and about how fast it passes (rate, which it does not).
 */
final class SimClock implements LockClock {
    private final SimWorld world;
    private final long offset;
    private final double rate;

    SimClock(final SimWorld world, final long offset, final double rate) {
        this.world = world;
        this.offset = offset;
        this.rate = rate;
    }

    /** Global time for a reading of this clock (rate 1 only, which is all trace validation uses). */
    long toGlobal(final long clockTime) {
        return clockTime - this.offset;
    }

    @Override
    public long millisecondTime() {
        return this.offset + (long) Math.floor(this.world.now() * this.rate);
    }

    @Override
    public void sleep(final long milliseconds) throws InterruptedException {
        // Wake at the first global time at which this clock has advanced by at least the requested amount.
        final long start = millisecondTime();
        long global = (long) Math.ceil(Math.max(0, milliseconds) / this.rate);
        this.world.sleep(global);
        while (millisecondTime() - start < milliseconds) {
            this.world.sleep(1);
        }
    }
}
