package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

/**
 * Simulation tests: many seeds of {@link LockSim} in each mode. Seeds and counts come from system properties
 * {@code sim.firstSeed} and {@code sim.seeds}; a failure prints the seed and the end of its trace. To replay one seed:
 * {@code mvn test -Dtest=LockSimTest#calm -Dsim.firstSeed=N -Dsim.seeds=1}.
 */
class LockSimTest {
    static long firstSeed() {
        return Long.getLong("sim.firstSeed", 1L);
    }

    static long seeds() {
        return Long.getLong("sim.seeds", 300L);
    }

    private static LockSim.Stats runMany(final LockSim.Mode mode, final long first, final long count) throws InterruptedException {
        final LockSim.Stats total = new LockSim.Stats();
        for (long seed = first; seed < first + count; seed++) {
            final LockSim.Stats s = LockSim.run(seed, mode);
            if (s.failure != null) {
                System.err.println("---- trace for " + mode + " seed " + seed + " (last lines) ----\n" + s.trace);
                fail(mode + " seed " + seed + " failed: " + s.failure + "\nreplay with -Dsim.firstSeed=" + seed + " -Dsim.seeds=1",
                    s.failure);
            }
            total.acquired += s.acquired;
            total.released += s.released;
            total.releaseFalse += s.releaseFalse;
            total.releaseThrew += s.releaseThrew;
            total.releaseFalseButApplied += s.releaseFalseButApplied;
            total.releaseFalseRaced += s.releaseFalseRaced;
            total.staleDataInherited += s.staleDataInherited;
            total.acquireFailed += s.acquireFailed;
            total.steals += s.steals;
            total.heartbeatsLost += s.heartbeatsLost;
            total.staleOps += s.staleOps;
            total.crashes += s.crashes;
            total.callbacks += s.callbacks;
        }
        System.out.println(mode + " seeds " + first + ".." + (first + count - 1) + ": " + total);
        return total;
    }

    @Test
    void calm() throws InterruptedException {
        final LockSim.Stats t = runMany(LockSim.Mode.CALM, firstSeed(), seeds());
        if (seeds() >= 50) {
            assertTrue(t.acquired > 10 * seeds() / 10, "too few acquisitions: " + t);
            assertTrue(t.staleOps > 0, "no stale-handle operations: " + t);
        }
    }

    @Test
    void lossy() throws InterruptedException {
        final LockSim.Stats t = runMany(LockSim.Mode.LOSSY, firstSeed(), seeds());
        if (seeds() >= 50) {
            assertTrue(t.steals > 0, "no lock was ever taken over: " + t);
            assertTrue(t.releaseThrew + t.releaseFalse > 0, "no release ever failed: " + t);
            assertTrue(t.crashes > 0, "no client crashed: " + t);
        }
    }

    /** The same seed gives the same run: the trace hash must match. */
    @Test
    void deterministic() throws InterruptedException {
        for (long seed = firstSeed(); seed < firstSeed() + Math.min(20, seeds()); seed++) {
            for (final LockSim.Mode mode : LockSim.Mode.values()) {
                final LockSim.Stats a = LockSim.run(seed, mode);
                final LockSim.Stats b = LockSim.run(seed, mode);
                if (a.traceHash != b.traceHash && a.fullTrace != null) {
                    try {
                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/nondet-a.txt"), a.fullTrace);
                        java.nio.file.Files.writeString(java.nio.file.Path.of("target/nondet-b.txt"), b.fullTrace);
                    } catch (final java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                assertEquals(a.traceHash, b.traceHash, "seed " + seed + " mode " + mode + " is not deterministic"
                    + " (run with -Dsim.fullTrace=true to write both traces to target/nondet-*.txt)");
            }
        }
    }

    /**
     * Assumption A2 is needed: when clocks run at different rates, some seed breaks mutual exclusion. This guards the
     * oracle as much as it documents the assumption: if no seed fails here, P1 checking is broken.
     */
    @Test
    void clockRateDriftBreaksMutualExclusion() throws InterruptedException {
        Throwable found = null;
        long seed;
        for (seed = 1; seed <= 2000 && found == null; seed++) {
            final LockSim.Stats s = LockSim.run(seed, LockSim.Mode.DRIFT);
            if (s.failure != null) {
                found = s.failure;
            }
        }
        assertNotNull(found, "no drift seed broke P1 in 2000 seeds");
        assertTrue(found.getMessage().startsWith("P1:"), "drift failure was not P1: " + found);
        System.out.println("drift broke P1 at seed " + (seed - 1) + ": " + found.getMessage());
    }
}
