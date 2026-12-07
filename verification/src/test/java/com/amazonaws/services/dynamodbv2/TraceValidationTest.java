package com.amazonaws.services.dynamodbv2;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Trace validation: runs the simulation with SimTrace on, then has TLC replay each log against the TLA+ model
 * (verification/tla/LockTrace.tla). Every log must be accepted: each step the client took is one the model allows,
 * and each handle the client returned has the lease start and lease the model computes.
 * <p>
 * This ties the model to the code. If the code changes in a way the model does not allow, this fails; if the model
 * changes, the same logs check the new model.
 * <p>
 * Needs tla2tools.jar and CommunityModules-deps.jar in {@code -Dtla.jars} (default ~/.local/opt/tla). Seeds per mode
 * from {@code -Dsim.traceSeeds} (default 20). Run with {@code mvn test -Dsim.groups=trace -Dsim.excludedGroups=}.
 */
@Tag("trace")
class TraceValidationTest {
    private static final Pattern FURTHEST = Pattern.compile("\"furthest line explained\", (\\d+)");

    private static String tlaJars() {
        final String dir = System.getProperty("tla.jars", System.getProperty("user.home") + "/.local/opt/tla");
        return dir + "/tla2tools.jar" + File.pathSeparator + dir + "/CommunityModules-deps.jar";
    }

    /** Runs TLC on one log; returns null if accepted, else a description of where it was rejected. */
    static String validate(final Path log) throws IOException, InterruptedException {
        final Path out = Files.createTempFile("tlc-", ".out");
        final Path tla = Paths.get("tla").toAbsolutePath();
        final Path states = Files.createTempDirectory("tlc-states-");
        final ProcessBuilder pb = new ProcessBuilder(Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
            "-XX:+UseParallelGC", "-cp", tlaJars(), "tlc2.TLC", "-noGenerateSpecTE", "-deadlock", "-workers", "1", "-metadir", states.toString(),
            "-config", "LockTrace.cfg", "LockTrace")
            .directory(tla.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        pb.environment().put("TRACE", log.toAbsolutePath().toString());
        final int rc = pb.start().waitFor();
        final String text = new String(Files.readAllBytes(out));
        Files.deleteIfExists(out);
        if (text.contains("Invariant NotDone is violated")) {
            return null;
        }
        final Matcher m = FURTHEST.matcher(text);
        if (m.find()) {
            final int explained = Integer.parseInt(m.group(1));
            final List<String> lines = Files.readAllLines(log);
            return log.getFileName() + ": the model cannot take line " + (explained + 1) + " of " + lines.size() + ": "
                + (explained < lines.size() ? lines.get(explained) : "(end)")
                + (explained > 0 ? "\n  after: " + lines.get(explained - 1) : "");
        }
        return log.getFileName() + ": TLC failed (exit " + rc + "):\n" + text.substring(Math.max(0, text.length() - 2000));
    }

    @Test
    void everySimulationLogIsABehaviorOfTheModel() throws Exception {
        Assumptions.assumeTrue(new File(tlaJars().split(File.pathSeparator)[0]).exists(), "tla2tools.jar not found");
        final Path dir = Paths.get("target", "tla-traces").toAbsolutePath();
        System.setProperty("sim.tlaTraceDir", dir.toString());
        final List<Path> logs = new ArrayList<>();
        final long seeds = Long.getLong("sim.traceSeeds", 20L);
        try {
            for (final LockSim.Mode mode : new LockSim.Mode[] {LockSim.Mode.CALM, LockSim.Mode.LOSSY}) {
                for (long seed = LockSimTest.firstSeed(); seed < LockSimTest.firstSeed() + seeds; seed++) {
                    final LockSim.Stats s = LockSim.run(seed, mode);
                    assertTrue(s.failure == null, mode + " seed " + seed + " failed in simulation: " + s.failure);
                    logs.addAll(s.tlaTraces);
                }
            }
        } finally {
            System.clearProperty("sim.tlaTraceDir");
        }
        final ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        final List<Future<String>> results = new ArrayList<>();
        for (final Path log : logs) {
            results.add(pool.submit(() -> validate(log)));
        }
        final List<String> rejected = Collections.synchronizedList(new ArrayList<>());
        long lines = 0;
        for (int i = 0; i < logs.size(); i++) {
            final String r = results.get(i).get();
            if (r != null) {
                rejected.add(r);
            }
            lines += Files.readAllLines(logs.get(i)).size();
        }
        pool.shutdown();
        System.out.println("trace validation: " + logs.size() + " logs, " + lines + " lines, " + rejected.size() + " rejected");
        assertTrue(rejected.isEmpty(), "TLC rejected " + rejected.size() + " of " + logs.size() + " logs:\n"
            + String.join("\n", rejected));
    }
}
