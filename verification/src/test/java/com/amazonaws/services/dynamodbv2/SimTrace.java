package com.amazonaws.services.dynamodbv2;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A log of one simulation run in the terms of the TLA+ model (verification/tla/LockProtocol.tla), one file per lock,
 * for trace validation: TLC replays each log against the model (LockTrace.tla) and must accept every step.
 * <p>
 * Each line is a JSON object with the same fields: e (event), t (global time), a (thread), c (client), and the
 * event's arguments. Request ids are numbered per lock in send order, as the model's {@code next} counts, and a
 * write's id stands for the RVN it writes.
 */
final class SimTrace {
    private static final class PerKey {
        final List<String> lines = new ArrayList<>();
        final Map<String, Integer> idOfRvn = new HashMap<>();
        int next = 1;
    }

    private final SimWorld world;
    private final Map<String, PerKey> keys = new TreeMap<>();

    SimTrace(final SimWorld world) {
        this.world = world;
    }

    private PerKey key(final String key) {
        return this.keys.computeIfAbsent(key, k -> new PerKey());
    }

    /** The model id of an RVN on this lock, or 0 if unknown (no RVN). */
    int idOf(final String key, final String rvn) {
        if (rvn == null) {
            return 0;
        }
        final Integer i = key(key).idOfRvn.get(rvn);
        return i == null ? 0 : i;
    }

    private void line(final String key, final String event, final String client, final String fields) {
        key(key).lines.add(String.format("{\"e\":\"%s\",\"t\":%d,\"a\":\"%s\",\"c\":\"%s\"%s}", event, this.world.now(),
            Thread.currentThread().getName(), client, fields));
    }

    private static String args(final int id, final String kind, final int cond, final long lease, final int rvn,
        final String out, final boolean ok, final long lookup) {
        return String.format(",\"id\":%d,\"kind\":\"%s\",\"cond\":%d,\"lease\":%d,\"rvn\":%d,\"out\":\"%s\",\"ok\":%s,\"lookup\":%d",
            id, kind, cond, lease, rvn, out, ok, lookup);
    }

    /** A consistent read was applied; {@code rvn} is the record's RVN then (null if absent). */
    void read(final String key, final String client, final String rvn) {
        line(key, "read", client, args(0, "", 0, 0, idOf(key, rvn), "", false, 0));
    }

    /**
     * A write was sent. Returns its id.
     *
     * @param newRvn the RVN it writes, or null for release and delete
     * @param condRvn the RVN its condition requires, or null
     */
    int send(final String key, final String client, final String kind, final String newRvn, final String condRvn, final long lease) {
        final PerKey k = key(key);
        final int id = k.next++;
        if (newRvn != null) {
            k.idOfRvn.put(newRvn, id);
        }
        line(key, "send", client, args(id, kind, idOf(key, condRvn), lease, 0, "", false, 0));
        return id;
    }

    /** The first attempt of write {@code id} that reached the table; {@code ok} is whether its condition held. */
    void apply(final String key, final String client, final int id, final boolean ok) {
        line(key, "apply", client, args(id, "", 0, 0, 0, "", ok, 0));
    }

    /** No attempt of write {@code id} reached the table. */
    void lose(final String key, final String client, final int id) {
        line(key, "lose", client, args(id, "", 0, 0, 0, "", false, 0));
    }

    /** The answer to write {@code id}: "ok", "ccf" (condition failed) or "err" (anything else). */
    void reply(final String key, final String client, final int id, final String out) {
        line(key, "reply", client, args(id, "", 0, 0, 0, out, false, 0));
    }

    /** The caller holds this handle now: its RVN, and its lease start and lease in global time. */
    void handle(final String key, final String client, final String rvn, final long lookup, final long lease) {
        line(key, "handle", client, args(0, "", 0, lease, idOf(key, rvn), "", false, lookup));
    }

    /** Writes one file per lock, named {@code prefix-<lock>.ndjson}. */
    List<Path> write(final Path dir, final String prefix) {
        final List<Path> out = new ArrayList<>();
        try {
            Files.createDirectories(dir);
            for (final Map.Entry<String, PerKey> e : this.keys.entrySet()) {
                final Path p = dir.resolve(prefix + "-" + e.getKey().replaceAll("[^A-Za-z0-9]", "_") + ".ndjson");
                Files.write(p, e.getValue().lines);
                out.add(p);
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }
}
