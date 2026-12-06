package com.amazonaws.services.dynamodbv2;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * A deterministic, single-threaded world for running real lock clients on simulated time.
 * <p>
 * Every thread in the world is a virtual thread, and the JVM is started with one carrier thread
 * ({@code -Djdk.virtualThreadScheduler.parallelism=1}), so exactly one world thread runs at a time. Threads
 * switch only when they block: in {@link #sleep}, which every simulated wait and every simulated network delay
 * goes through, or on a monitor, {@code join} or park. Time moves only when every thread is blocked: the driver
 * then pops the earliest wake-up, sets the time to it and wakes that thread. Wake-ups due at the same time are
 * ordered by a seeded random tie-break, so the seed picks the interleaving and a seed replays exactly.
 * <p>
 * Java 24+ is needed: before JEP 491 a virtual thread blocked inside {@code synchronized} pinned the only carrier.
 */
final class SimWorld {
    /** Thrown inside world threads when the run ends, to unwind them. An Error so client code does not catch it. */
    static final class Stopped extends Error {
        Stopped() {
            super("simulation stopped", null, false, false);
        }
    }

    private static final class Wake implements Comparable<Wake> {
        final long time;
        final long tieBreak;
        final long seq;
        final Thread thread;
        volatile boolean fired;

        Wake(final long time, final long tieBreak, final long seq, final Thread thread) {
            this.time = time;
            this.tieBreak = tieBreak;
            this.seq = seq;
            this.thread = thread;
        }

        @Override
        public int compareTo(final Wake o) {
            if (this.time != o.time) {
                return Long.compare(this.time, o.time);
            }
            if (this.tieBreak != o.tieBreak) {
                return Long.compare(this.tieBreak, o.tieBreak);
            }
            return Long.compare(this.seq, o.seq);
        }
    }

    final long seed;
    final Random random;
    private long now = 0;
    private long seq = 0;
    private final PriorityQueue<Wake> queue = new PriorityQueue<>();
    private final List<Thread> threads = new ArrayList<>();
    private final List<Thread> actors = new ArrayList<>();
    private volatile boolean stopped = false;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private long traceHash = 1125899906842597L;
    private long traceLines = 0;
    private Thread driver;
    private int heartbeatThreads = 0;
    /* The whole trace, kept only when -Dsim.fullTrace=true (for diffing two runs of a seed). */
    private final StringBuilder full = Boolean.getBoolean("sim.fullTrace") ? new StringBuilder() : null;
    /* Counts sleeps, thread starts and thread ends: how the driver tells that world threads made progress. */
    private volatile long progress = 0;

    SimWorld(final long seed) {
        this.seed = seed;
        this.random = new Random(seed);
    }

    /** The global simulated time in milliseconds. */
    long now() {
        return this.now;
    }

    /** Appends a line to the trace. Only the last few hundred lines are kept; all of them feed the hash. */
    void trace(final String line) {
        final String l = this.now + " " + Thread.currentThread().getName() + " " + line;
        for (int i = 0; i < l.length(); i++) {
            this.traceHash = 31 * this.traceHash + l.charAt(i);
        }
        this.traceLines++;
        this.recent.addLast(l);
        if (this.full != null) {
            this.full.append(l).append('\n');
        }
        if (this.recent.size() > 400) {
            this.recent.removeFirst();
        }
    }

    long traceHash() {
        return this.traceHash ^ this.traceLines;
    }

    String fullTrace() {
        return this.full == null ? null : this.full.toString();
    }

    String recentTrace() {
        return String.join("\n", this.recent);
    }

    /** Records a property violation or unexpected exception; the run stops at the next step. */
    void fail(final Throwable t) {
        this.failure.compareAndSet(null, t);
    }

    Throwable failure() {
        return this.failure.get();
    }

    /** Creates an unstarted world thread. */
    Thread newThread(final String requestedName, final Runnable body) {
        // The client numbers its heartbeat threads from a JVM-wide counter; renumber them per world so traces of
        // one seed match across runs.
        final String name = requestedName.startsWith("dynamodb-lock-client-") ? "heartbeat" + (this.heartbeatThreads++)
            : requestedName;
        final Thread t = Thread.ofVirtual().name(name).unstarted(() -> {
            this.progress++;
            try {
                body.run();
            } catch (final Stopped s) {
                // normal end of run
            } catch (final Throwable x) {
                if (!this.stopped) {
                    fail(new AssertionError("uncaught exception in " + Thread.currentThread().getName(), x));
                }
            } finally {
                this.progress++;
            }
        });
        this.threads.add(t);
        return t;
    }

    /** Starts an actor: the run ends when every actor has finished (or at the time limit). */
    Thread startActor(final String name, final Runnable body) {
        final Thread t = newThread(name, body);
        this.actors.add(t);
        t.start();
        return t;
    }

    /** A thread factory for the lock client's background and session-monitor threads. */
    Function<String, ThreadFactory> threadCreator() {
        return (String name) -> (Runnable r) -> newThread(name, r);
    }

    /** Draws a random number; only world threads (one at a time) call this, so draws are deterministic. */
    long between(final long lo, final long hiInclusive) {
        return lo + (long) (this.random.nextDouble() * (hiInclusive - lo + 1));
    }

    boolean chance(final double p) {
        return this.random.nextDouble() < p;
    }

    /**
     * Blocks the calling world thread for {@code duration} milliseconds of global simulated time.
     *
     * @throws InterruptedException if the thread is interrupted while waiting
     */
    void sleep(final long duration) throws InterruptedException {
        if (this.stopped) {
            throw new Stopped();
        }
        if (Thread.currentThread() == this.driver || !Thread.currentThread().isVirtual()) {
            throw new IllegalStateException("sleep called outside a world thread: " + Thread.currentThread());
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
        this.progress++;
        final Wake w = new Wake(this.now + Math.max(0, duration), this.random.nextLong(), this.seq++, Thread.currentThread());
        this.queue.add(w);
        while (!w.fired) {
            LockSupport.park(this);
            if (this.stopped) {
                throw new Stopped();
            }
            if (!w.fired && Thread.interrupted()) {
                this.queue.remove(w);
                throw new InterruptedException();
            }
        }
    }

    /**
     * Yields until no other world thread can make progress. Runs on the driver.
     * <p>
     * A virtual thread waiting to enter a monitor held by a sleeping thread can still report RUNNABLE while it retries
     * the monitor, so "no thread is RUNNABLE" is not enough. Instead the driver also stops once many yields in a row
     * changed nothing: no thread slept, started or finished. On one carrier each yield lets every queued thread run
     * until it blocks, so a thread that stays RUNNABLE through those rounds without progress is waiting on a monitor.
     */
    private void settle() {
        long last = this.progress;
        int stable = 0;
        int realWaits = 0;
        while (true) {
            boolean waiting = false;
            for (final Thread t : this.threads) {
                final Thread.State s = t.getState();
                if (s == Thread.State.RUNNABLE || s == Thread.State.BLOCKED) {
                    waiting = true;
                    break;
                }
            }
            if (!waiting) {
                return;
            }
            Thread.yield();
            if (this.progress != last) {
                stable = 0;
                last = this.progress;
                continue;
            }
            if (++stable < 20) {
                continue;
            }
            // Nothing moved in 20 yields. A thread blocked on a monitor is woken by the JDK's "VirtualThread-unblocker"
            // platform thread after the owner exits, which takes real time. Give it that time before deciding the
            // monitor is held by a sleeping thread. The monitor's owner and the order of waiters do not depend on
            // this wait; only whether the wake-up has landed yet does, and a few milliseconds is ample for that.
            if (realWaits++ < 5) {
                stable = 0;
                try {
                    Thread.sleep(1);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            return;
        }
    }

    private boolean anyInRealTimedWait() {
        for (final Thread t : this.threads) {
            if (t.getState() == Thread.State.TIMED_WAITING) {
                return true;
            }
        }
        return false;
    }

    private boolean actorsDone() {
        for (final Thread t : this.actors) {
            if (t.isAlive()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Runs the world until every actor has finished or {@code timeLimit} is reached.
     *
     * @param setup  runs first, on a world thread; starts actors
     * @param check  runs after every step, on the driver, while no world thread is running
     */
    void run(final Runnable setup, final long timeLimit, final Runnable check) throws InterruptedException {
        final Thread d = Thread.ofVirtual().name("driver").unstarted(() -> {
            try {
                startActor("setup", setup);
                while (this.failure.get() == null) {
                    settle();
                    check.run();
                    if (this.failure.get() != null || actorsDone()) {
                        break;
                    }
                    if (this.queue.isEmpty() && anyInRealTimedWait()) {
                        // A scripted test is waiting in real time (for a platform thread); simulated time stands still.
                        Thread.sleep(1);
                        continue;
                    }
                    final Wake w = this.queue.poll();
                    if (w == null) {
                        fail(new AssertionError("deadlock: actors are blocked and nothing is scheduled"));
                        break;
                    }
                    if (w.time > timeLimit) {
                        fail(new AssertionError("time limit " + timeLimit + " ms reached with actors still running"));
                        break;
                    }
                    this.now = w.time;
                    w.fired = true;
                    LockSupport.unpark(w.thread);
                }
            } catch (final Throwable t) {
                fail(t);
            } finally {
                this.stopped = true;
                for (int round = 0; round < 1000; round++) {
                    boolean alive = false;
                    for (final Thread t : new ArrayList<>(this.threads)) {
                        if (t.isAlive()) {
                            alive = true;
                            LockSupport.unpark(t);
                        }
                    }
                    if (!alive) {
                        break;
                    }
                    Thread.yield();
                }
            }
        });
        this.driver = d;
        d.start();
        d.join();
    }
}
