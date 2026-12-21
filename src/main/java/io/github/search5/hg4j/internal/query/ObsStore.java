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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Reads {@code <store>/obsstore}, format versions 0 and 1.
 *
 * <p>A damaged file is neither silently dropped nor repaired; it raises {@code CORRUPT}, because dropping it would reveal
 * hidden changesets. The file is scanned once and markers are handed to a consumer one at a time, never loaded as a whole.
 *
 * @implNote Records are bounded by {@code MAX_RECORD} (256 MiB). The stored length is not trusted for allocation:
 *     {@code readNBytes} allocates only what is actually present. A version 1 marker stores its time zone in minutes (stored as
 *     seconds in {@link ObsMarker}); the parent count 3 means "not recorded".
 */
public final class ObsStore {
    private static final int MAX_RECORD = 1 << 28;

    private ObsStore() {}

    /**
     * Reads all markers into a list.
     *
     * @param file obsstore file; a missing file gives an empty list
     * @return the markers in file order
     * @throws IOException on read failure
     * @throws RepoFormatException with {@code CORRUPT} if the file is damaged
     */
    public static List<ObsMarker> read(Path file) throws IOException {
        List<ObsMarker> out = new ArrayList<>();
        scan(file, out::add);
        return out;
    }

    /** Hands the markers of the file to {@code sink} in order; a missing file or a file of at most one byte has no markers. */
    public static void scan(Path file, Consumer<ObsMarker> sink) throws IOException {
        scan(file, sink, null);
    }

    /**
     * Like {@link #scan(Path, Consumer)}, but if {@code journal} (the marker of an unfinished transaction) exists, a partly
     * written record at the end is ignored. Without the journal a truncated record is {@code CORRUPT}.
     */
    public static void scan(Path file, Consumer<ObsMarker> sink, @org.jspecify.annotations.Nullable Path journal) throws IOException {
        try (InputStream raw = open(file); DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 1 << 16))) {
            int version = in.read();
            int first = in.read();
            if (version < 0 || first < 0) {
                return; // zero or one byte: no markers
            }
            if (version != 0 && version != 1) {
                throw bad("parsing obsolete marker: unknown version " + version);
            }
            for (; first >= 0; first = in.read()) {
                try {
                    sink.accept(version == 1 ? readV1(first, in) : readV0(first, in));
                } catch (EOFException e) {
                    if (journal != null && java.nio.file.Files.exists(journal)) {
                        return;
                    }
                    throw bad("parsing obsolete marker: record is truncated");
                }
            }
        } catch (NoSuchFileException e) {
            // no markers
        }
    }

    /**
     * Reads the payload of a received {@code obsmarkers} part: a version byte and the records, handed to {@code sink} one at a time.
     *
     * @param in the payload
     * @param sink receiver of the parsed markers
     * @throws RepoFormatException with {@code CORRUPT} if the payload is empty, has an unknown version, is cut off, has a record
     *     whose length does not fit, or has bytes that are not a record; the text is the reason without server paths
     * @throws IOException on read failure (including a failure thrown by the input)
     */
    public static void readPart(InputStream in, Consumer<ObsMarker> sink) throws IOException {
        DataInputStream data = new DataInputStream(in);
        int version = data.read();
        if (version < 0) {
            throw bad("parsing obsolete marker: the part is empty");
        }
        if (version != 0 && version != 1) {
            throw bad("parsing obsolete marker: unknown version " + version);
        }
        for (int first = data.read(); first >= 0; first = data.read()) {
            try {
                sink.accept(version == 1 ? readV1(first, data) : readV0(first, data));
            } catch (EOFException e) {
                throw bad("parsing obsolete marker: record is truncated");
            }
        }
    }

    /**
     * Reads the markers stored from a byte offset to the end of the file, ignoring any transaction journal (the offset must be the
     * start of a record the same transaction wrote).
     *
     * @param file the obsstore file
     * @param offset the start of the first record to read
     * @param sink receiver
     * @throws IOException on read failure or damage
     */
    public static void scanFrom(Path file, long offset, Consumer<ObsMarker> sink) throws IOException {
        try (InputStream raw = Files.newInputStream(file)) {
            int version = raw.read();
            if (raw.skip(offset - 1) != offset - 1) {
                throw bad("parsing obsolete marker: record is truncated");
            }
            DataInputStream in = new DataInputStream(new BufferedInputStream(raw, 1 << 16));
            for (int first = in.read(); first >= 0; first = in.read()) {
                try {
                    sink.accept(version == 1 ? readV1(first, in) : readV0(first, in));
                } catch (EOFException e) {
                    throw bad("parsing obsolete marker: record is truncated");
                }
            }
        }
    }

    /** Receiver for {@link #scanRaw}: a marker and its original bytes exactly as the marker occupies them in the file (either version). */
    public interface RawSink {
        /**
         * Receives one marker.
         *
         * @param marker parsed marker
         * @param raw the bytes of this marker as stored
         * @throws IOException if the receiver fails
         */
        void accept(ObsMarker marker, byte[] raw) throws IOException;
    }

    /**
     * Like {@link #scan} but also hands over the stored bytes of each marker, so that markers can be moved to another
     * repository without being encoded again.
     *
     * @param file obsstore file
     * @param sink receiver
     * @return the format version of the file (0 or 1), or -1 if the file is missing or empty
     * @throws IOException on read failure
     * @throws RepoFormatException with {@code CORRUPT} if the file is damaged (a truncated record is always an error here)
     * @implNote The file is streamed and only the bytes of one marker are held at a time, because a remote can make the file
     *     grow by pushing.
     */
    public static int scanRaw(Path file, RawSink sink) throws IOException {
        try (InputStream raw = open(file)) {
            Recording rec = new Recording(new BufferedInputStream(raw, 1 << 16));
            DataInputStream in = new DataInputStream(rec);
            int version = in.read();
            rec.record.reset();
            int first = version < 0 ? -1 : in.read();
            if (first < 0) {
                return -1;
            }
            if (version != 0 && version != 1) {
                throw bad("parsing obsolete marker: unknown version " + version);
            }
            for (;; rec.record.reset(), first = in.read()) {
                if (first < 0) {
                    return version;
                }
                ObsMarker m;
                try {
                    m = version == 1 ? readV1(first, in) : readV0(first, in);
                } catch (EOFException e) {
                    throw bad("parsing obsolete marker: record is truncated");
                }
                sink.accept(m, rec.record.toByteArray());
            }
        } catch (NoSuchFileException e) {
            return -1;
        }
    }

    /**
     * Opens a file that may be being written: if a {@code journal} next to it records a length for the obsstore, only that many
     * bytes are read. The file is append-only, so everything before that length is already committed and damage inside it is an
     * error as usual.
     */
    private static InputStream open(Path file) throws IOException {
        long limit = journaled(file);
        InputStream in = Files.newInputStream(file);
        return limit < 0 ? in : new Bounded(in, limit);
    }

    private static long journaled(Path file) throws IOException {
        String prefix = file.getFileName() + "\0";
        try (var lines = Files.newBufferedReader(file.resolveSibling("journal"), StandardCharsets.ISO_8859_1)) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.startsWith(prefix)) {
                    String length = line.substring(prefix.length());
                    // A partly written line (not a number) means nothing was appended to that file yet.
                    return length.matches("[0-9]{1,18}") ? Long.parseLong(length) : -1;
                }
            }
        } catch (NoSuchFileException e) {
            // no transaction in progress
        }
        return -1;
    }

    /** Input that exposes only the first {@code left} bytes. */
    private static final class Bounded extends java.io.FilterInputStream {
        private long left;

        Bounded(InputStream in, long left) {
            super(in);
            this.left = left;
        }

        @Override
        public int read() throws IOException {
            if (left <= 0) {
                return -1;
            }
            int b = super.read();
            if (b >= 0) {
                left--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) {
                return len == 0 ? 0 : -1;
            }
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) {
                left -= n;
            }
            return n;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(super.available(), left);
        }

        @Override
        public long skip(long n) throws IOException {
            long done = super.skip(Math.min(n, left));
            left -= done;
            return done;
        }
    }

    /** Input that also collects the bytes read through it. */
    private static final class Recording extends java.io.FilterInputStream {
        final java.io.ByteArrayOutputStream record = new java.io.ByteArrayOutputStream();

        Recording(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                record.write(b);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                record.write(b, off, n);
            }
            return n;
        }
    }

    private static ObsMarker readV1(int firstByte, DataInputStream in) throws IOException {
        int size = (firstByte << 24) | (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
        if (size < 4 + 8 + 2 + 2 + 3 || size > MAX_RECORD || size < 0) {
            throw bad("parsing obsolete marker: bad record length");
        }
        // Do not preallocate the declared size; readNBytes allocates only what is actually there.
        byte[] body = in.readNBytes(size - 4);
        if (body.length < size - 4) {
            throw new EOFException();
        }
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(body);
        double time = b.getDouble();
        int tzMinutes = b.getShort();
        int flags = b.getShort() & 0xffff;
        int nsucc = b.get() & 0xff;
        int nparents = b.get() & 0xff;
        int nmeta = b.get() & 0xff;
        if (nparents > 3) {
            // Valid parent counts are 0, 1, 2 and 3 (not recorded). Mercurial 7.2 dies with an exception on 4 or more; this
            // library ends with a clean error instead.
            throw bad("parsing obsolete marker: bad parent count");
        }
        int w = (flags & 2) != 0 ? 32 : 20;
        int parentCount = nparents == 3 ? 0 : nparents;
        long need = (long) w * (1 + nsucc + parentCount) + 2L * nmeta;
        if (need > b.remaining()) {
            throw bad("parsing obsolete marker: record is shorter than its header says");
        }
        byte[] prec = take(b, w);
        List<byte[]> succ = new ArrayList<>();
        for (int i = 0; i < nsucc; i++) {
            succ.add(take(b, w));
        }
        List<byte[]> parents = null;
        if (nparents != 3 && nparents != 0) {
            parents = new ArrayList<>();
            for (int i = 0; i < nparents; i++) {
                parents.add(take(b, w));
            }
        }
        int[] kl = new int[nmeta];
        int[] vl = new int[nmeta];
        long total = 0;
        for (int i = 0; i < nmeta; i++) {
            kl[i] = b.get() & 0xff;
            vl[i] = b.get() & 0xff;
            total += kl[i] + vl[i];
        }
        if (total > b.remaining()) {
            throw bad("parsing obsolete marker: metadata is longer than the record");
        }
        List<byte[][]> meta = new ArrayList<>();
        for (int i = 0; i < nmeta; i++) {
            meta.add(new byte[][] {take(b, kl[i]), take(b, vl[i])});
        }
        return new ObsMarker(prec, succ, flags, time, tzMinutes * 60, parents, meta);
    }

    private static ObsMarker readV0(int nsucc, DataInputStream in) throws IOException {
        long metaLen = in.readInt() & 0xffffffffL;
        int flags = in.readUnsignedByte();
        if (metaLen > MAX_RECORD) {
            throw bad("parsing obsolete marker: bad metadata length");
        }
        byte[] prec = new byte[20];
        in.readFully(prec);
        List<byte[]> succ = new ArrayList<>();
        for (int i = 0; i < nsucc; i++) {
            byte[] s = new byte[20];
            in.readFully(s);
            succ.add(s);
        }
        byte[] metaBytes = in.readNBytes((int) metaLen);
        if (metaBytes.length < metaLen) {
            throw bad("parsing obsolete marker: metadata is too short, " + metaLen + " bytes expected, got " + metaBytes.length);
        }
        double time = 0;
        int tz = 0;
        byte[] p1 = null;
        byte[] p2 = null;
        boolean hasParentKey = false;
        List<byte[][]> meta = new ArrayList<>();
        int pos = 0;
        while (pos < metaBytes.length) { // no field follows a trailing NUL
            int end = pos;
            while (end < metaBytes.length && metaBytes[end] != 0) {
                end++;
            }
            int colon = pos;
            while (colon < end && metaBytes[colon] != ':') {
                colon++;
            }
            if (colon >= end) {
                throw bad("parsing obsolete marker: metadata is not key:value");
            }
            byte[] key = java.util.Arrays.copyOfRange(metaBytes, pos, colon);
            byte[] val = java.util.Arrays.copyOfRange(metaBytes, colon + 1, end);
            String k = new String(key, StandardCharsets.ISO_8859_1);
            String v = new String(val, StandardCharsets.ISO_8859_1);
            switch (k) {
                case "date" -> {
                    // a date that is not a number reads as time 0
                    String[] parts = v.split(" ", 2);
                    time = "nan".equalsIgnoreCase(parts[0]) ? Double.NaN : number(parts[0]);
                    tz = parts.length > 1 ? (int) number(parts[1]) : 0;
                }
                case "p1" -> {
                    p1 = nodeOrNull(v);
                    hasParentKey |= p1 != null;
                }
                case "p2" -> {
                    p2 = nodeOrNull(v);
                    hasParentKey |= p2 != null;
                }
                case "p0" -> {
                    meta.add(new byte[][] {key, val});
                    hasParentKey = true;
                }
                default -> meta.add(new byte[][] {key, val});
            }
            pos = end + 1;
        }
        List<byte[]> parents = null;
        if (hasParentKey) {
            parents = new ArrayList<>();
            if (p1 != null) {
                parents.add(p1);
            }
            if (p2 != null) {
                parents.add(p2);
            }
        }
        return new ObsMarker(prec, succ, flags, time, tz, parents, meta);
    }

    private static double number(String text) {
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** A value that is not 40 hex digits counts as no parent recorded. */
    private static byte @Nullable [] nodeOrNull(String hex) {
        if (hex.length() != 40 || !hex.chars().allMatch(c -> java.util.HexFormat.isHexDigit(c))) {
            return null;
        }
        return java.util.HexFormat.of().parseHex(hex);
    }

    private static byte[] take(java.nio.ByteBuffer b, int n) {
        byte[] out = new byte[n];
        b.get(out);
        return out;
    }

    private static RepoFormatException bad(String message) {
        return new RepoFormatException(HgErrorKind.CORRUPT, message);
    }
}
