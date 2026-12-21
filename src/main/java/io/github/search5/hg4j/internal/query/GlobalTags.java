/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.query;

import io.github.search5.hg4j.internal.common.TextDecoding;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Builds the global tag table from {@code .hgtags} files and merges several files and local tags into it.
 *
 * <p>The input is the byte stream of one {@code .hgtags} file and the output maps a name to (value, history lines). Within one
 * file, the value of a name is the node of its last line and the nodes of the earlier lines are its history lines, in order and
 * with duplicates. Several files are added one at a time with {@link #combine}. The class does not read the repository.
 *
 * @implNote Memory must grow with the number of (name, distinct value) pairs, not with the file size, so the history is kept only
 *     as "value to number of occurrences" plus the total length. The merge rules only ask whether a value is in the list and how
 *     long the list is, and the merged list is (later list) + (values of the earlier list that are not in the later list), so
 *     counts give the same answers as the lines themselves.
 */
public final class GlobalTags {
    private GlobalTags() {}

    /**
     * Map key with content-based equality over a byte array.
     *
     * @param bytes the key bytes (not copied)
     */
    public record Key(byte[] bytes) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Arrays.equals(bytes, k.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }

    /**
     * State of one tag name.
     *
     * @param value current value (node bytes)
     * @param history number of occurrences per earlier value (key: node bytes as ISO-8859-1 text)
     * @param historyLength total number of earlier-value lines
     */
    public record Entry(byte[] value, Map<String, Integer> history, long historyLength) {}

    private static String key(byte[] node) {
        return new String(node, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Supplier of a file's bytes; resolving LFS objects, censorship and decompression is up to the caller. */
    public interface Source {
        /**
         * Writes the file content to {@code out}.
         *
         * @param out destination
         * @throws IOException on read or write failure
         */
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * Parses one file.
     *
     * @param source supplier of the file bytes
     * @param maxLine lines longer than this (excluding the line break) are dropped without being collected
     * @param fallback charset for names that are not valid UTF-8; names are stored as UTF-8 bytes
     * @param cancelled polled periodically (about every MiB) while the stream is processed; if true, parsing ends with the
     *     exception from {@code onCancel}
     * @param onCancel creates the exception that reports cancellation
     * @return name to state, in order of first appearance
     * @throws IOException on read failure or cancellation
     */
    public static Map<Key, Entry> readFile(Source source, long maxLine, java.nio.charset.Charset fallback, BooleanSupplier cancelled,
            java.util.function.Supplier<IOException> onCancel) throws IOException {
        Map<Key, Entry> out = new LinkedHashMap<>();
        Lines lines = new Lines(out, (int) Math.min(maxLine, Integer.MAX_VALUE - 8), fallback, cancelled, onCancel);
        source.writeTo(lines);
        lines.endLine();
        return out;
    }

    /** Output stream that splits lines and enforces the line limit; lines end at {@code \n}, {@code \r\n} or a lone {@code \r}. */
    private static final class Lines extends OutputStream {
        private static final int CANCEL_EVERY = 1 << 20;
        private final Map<Key, Entry> out;
        private final int maxLine;
        private final java.nio.charset.Charset fallback;
        private final BooleanSupplier cancelled;
        private final java.util.function.Supplier<IOException> onCancel;
        private byte[] buf = new byte[256];
        private int len;
        private boolean tooLong;
        private long sinceCheck;

        Lines(Map<Key, Entry> out, int maxLine, java.nio.charset.Charset fallback, BooleanSupplier cancelled,
                java.util.function.Supplier<IOException> onCancel) {
            this.fallback = fallback;
            this.out = out;
            this.maxLine = maxLine;
            this.cancelled = cancelled;
            this.onCancel = onCancel;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            sinceCheck += n;
            if (sinceCheck >= CANCEL_EVERY) {
                sinceCheck = 0;
                if (cancelled.getAsBoolean()) {
                    throw onCancel.get();
                }
            }
            int start = off;
            int end = off + n;
            for (int i = off; i < end; i++) {
                if (b[i] == '\n' || b[i] == '\r') {
                    append(b, start, i);
                    endLine();
                    start = i + 1;
                }
            }
            append(b, start, end);
        }

        private void append(byte[] b, int from, int to) {
            int add = to - from;
            if (add <= 0 || tooLong) {
                return;
            }
            if ((long) len + add > maxLine) {
                tooLong = true;
                len = 0;
                return;
            }
            if (len + add > buf.length) {
                buf = Arrays.copyOf(buf, (int) Math.min((long) maxLine, Math.max((long) buf.length * 2, (long) len + add)));
            }
            System.arraycopy(b, from, buf, len, add);
            len += add;
        }

        void endLine() {
            if (len > 0 && !tooLong) {
                TagLines.parse(Arrays.copyOf(buf, len)).forEach(l -> record(out,
                        TextDecoding.decode(l.name(), fallback).getBytes(java.nio.charset.StandardCharsets.UTF_8), l.node()));
            }
            len = 0;
            tooLong = false;
        }
    }

    private static void record(Map<Key, Entry> out, byte[] name, byte[] node) {
        Key k = new Key(name);
        Entry before = out.get(k);
        if (before == null) {
            out.put(k, new Entry(node, new HashMap<>(), 0));
            return;
        }
        before.history().merge(key(before.value()), 1, Integer::sum);
        out.put(k, new Entry(node, before.history(), before.historyLength() + 1));
    }

    /**
     * Adds one more file ({@code next}) to the result so far ({@code acc}).
     *
     * <p>A name present on only one side is kept as it is; for a name on both sides the value and the history lines are decided
     * separately.
     *
     * <p>Value: if the two values are equal, that value. Otherwise two questions are asked. "Already knew": is the new value
     * among the history lines so far? "Knew backwards": is the value so far among the history lines of the new file? If the new
     * value was not known, the new value wins; if it was known but not backwards, the value so far is kept; if each knows the
     * other, the side with more history lines wins (the new value on a tie).
     *
     * <p>History lines: all history lines of the new file, followed by those history lines so far whose value is not in the new
     * file's history, in their original order. Because the history is held as counts per value, a value is moved or dropped as a
     * whole. These lines are the same whichever value wins.
     *
     * @param acc result so far; not modified
     * @param next the file to add
     * @return a new table
     */
    public static Map<Key, Entry> combine(Map<Key, Entry> acc, Map<Key, Entry> next) {
        Map<Key, Entry> out = new LinkedHashMap<>(acc);
        for (Map.Entry<Key, Entry> added : next.entrySet()) {
            Entry now = acc.get(added.getKey());
            Entry fresh = added.getValue();
            out.put(added.getKey(), now == null ? fresh : joinOne(now, fresh));
        }
        return out;
    }

    /** Outcome of the value decision in {@link #combine}. */
    private enum Verdict { SAME, NEW_UNKNOWN, KEEP_CURRENT, BOTH_KNOW }

    private static Verdict judge(Entry now, Entry fresh) {
        if (Arrays.equals(now.value(), fresh.value())) {
            return Verdict.SAME;
        }
        boolean alreadyKnew = now.history().containsKey(key(fresh.value()));
        if (!alreadyKnew) {
            return Verdict.NEW_UNKNOWN;
        }
        boolean knewBackwards = fresh.history().containsKey(key(now.value()));
        return knewBackwards ? Verdict.BOTH_KNOW : Verdict.KEEP_CURRENT;
    }

    private static Entry joinOne(Entry now, Entry fresh) {
        byte[] chosen = switch (judge(now, fresh)) {
            case SAME, NEW_UNKNOWN -> fresh.value();
            case KEEP_CURRENT -> now.value();
            case BOTH_KNOW -> now.historyLength() > fresh.historyLength() ? now.value() : fresh.value();
        };
        Map<String, Integer> lines = new HashMap<>(fresh.history());
        long total = fresh.historyLength();
        for (Map.Entry<String, Integer> old : now.history().entrySet()) {
            if (!fresh.history().containsKey(old.getKey())) {
                lines.put(old.getKey(), old.getValue());
                total += old.getValue();
            }
        }
        return new Entry(chosen, lines, total);
    }

    /**
     * Table with local tags applied.
     *
     * @param table the merged table
     * @param local names whose value comes from the local file (local tags, which cannot be removed)
     */
    public record Overlay(Map<Key, Entry> table, java.util.Set<Key> local) {}

    /**
     * Applies the local tag file ({@code .hg/localtags}) after the global table, as if it were one more file.
     *
     * <p>Observed Mercurial 7.2 (the standard and the Rust implementations agree): a name whose last local value is a node that
     * is not visible in the repository is dropped entirely (the null node is kept); the others compete with the global value by
     * the same rules as {@link #combine}. So if the global history contains the local value and the local history does not
     * contain the global value, the global value wins (the global tag was moved past the local value); if the values are equal,
     * the local one wins. A name whose local value wins is a local tag.
     *
     * @param global the global table
     * @param localFile the parsed local file
     * @param knownNode tells whether a 20-byte node is visible in this view
     * @return the merged table and the names that are local tags
     */
    public static Overlay overlayLocal(Map<Key, Entry> global, Map<Key, Entry> localFile, java.util.function.Predicate<byte[]> knownNode) {
        Map<Key, Entry> kept = new LinkedHashMap<>();
        for (Map.Entry<Key, Entry> e : localFile.entrySet()) {
            byte[] v = e.getValue().value();
            if (v.length == 20 && (isNull(v) || knownNode.test(v))) {
                kept.put(e.getKey(), e.getValue());
            }
        }
        Map<Key, Entry> table = combine(global, kept);
        java.util.Set<Key> local = new java.util.HashSet<>();
        for (Map.Entry<Key, Entry> e : kept.entrySet()) {
            if (Arrays.equals(table.get(e.getKey()).value(), e.getValue().value())) {
                local.add(e.getKey());
            }
        }
        return new Overlay(table, local);
    }

    /** Tells whether {@code node} is the null node (20 zero bytes). */
    public static boolean isNull(byte[] node) {
        if (node.length != 20) {
            return false;
        }
        for (byte b : node) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
