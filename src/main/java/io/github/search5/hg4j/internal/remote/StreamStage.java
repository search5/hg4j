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
package io.github.search5.hg4j.internal.remote;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.exchange.UrlQuote;
import io.github.search5.hg4j.internal.revlog.Revlog;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Unpacks a received stream (a {@code STREAM2} part or the answer of {@code stream_out}) into a scratch directory outside the
 * store and validates it there.
 *
 * <p>Nothing is written to the repository, so the repository does not change before the whole response has arrived. On any
 * failure the scratch directory is deleted and no trace is left. Must be closed, which deletes the scratch directory.
 *
 * @implNote Validation finishes before anything is installed. An unknown requirement is rejected before any entry is read.
 *     Entry names must be repository format files (filelog, manifest, changelog, and {@code phaseroots}); absolute paths,
 *     {@code ..} or {@code .} components, empty components, and NUL are rejected, and tree-manifest entries
 *     ({@code meta/}) are unsupported. Only store files are kept: {@code .hg/cache} entries (kind {@code c}) are checked by name
 *     and dropped, and nodemap files ({@code 00changelog.n}, {@code 00changelog-<id>.nd}, and the same for the manifest) are read
 *     and dropped because the receiving repository has no {@code persistent-nodemap} requirement. File contents are copied
 *     through a fixed 64 KiB buffer; neither the content nor the declared length is held on the heap, and a declared length is
 *     never preallocated. The sum of entry sizes must equal the declared byte count, and each entry is checked against the
 *     remaining count. Bytes after the last entry are accepted, as in Mercurial (they are discarded at the end of the part;
 *     there is no security reason to reject them). The {@code phaseroots} file is limited to 64 MiB and every line must be
 *     {@code 1} or {@code 2}, a space, and 40 hexadecimal digits.
 */
final class StreamStage implements Closeable {
    /** One unpacked file; the logical path is text with one char per byte. */
    record Entry(String logical, Path file, long size) {}

    private static final int NAME_MAX = 1 << 16;
    private static final int LINE_MAX = 1 << 16;
    private static final long PHASEROOTS_MAX = 64L << 20;
    private static final Pattern NODEMAP = Pattern.compile("^(00changelog|00manifest)(\\.n|-[0-9a-f]+\\.nd)$");
    private static final Pattern PHASE_LINE = Pattern.compile("^[12] [0-9a-f]{40}$");
    private static final Set<String> FIXED = Set.of("00changelog.i", "00changelog.d", "00manifest.i", "00manifest.d", "phaseroots");

    private final Path dir;
    private final List<Entry> files = new ArrayList<>();
    private final Set<String> seen = new HashSet<>();
    private final SortedSet<String> requirements = new TreeSet<>();
    private boolean closed;

    private StreamStage(Path dir) {
        this.dir = dir;
    }

    /** Result of a name check: keep the entry, or read and drop it. */
    private enum Action { STAGE, SKIP }

    /**
     * Unpacks a {@code STREAM2} part.
     *
     * @param dir scratch directory to create
     * @param part the part, with {@code bytecount}, {@code filecount}, and {@code requirements} parameters
     * @param wd checked between entries and chunks
     * @return the unpacked stream
     * @throws IOException with kind {@code BAD_BUNDLE} (malformed or unsafe stream) or {@code UNSUPPORTED_REQUIREMENT}, or on
     *     a read failure
     */
    static StreamStage receive(Path dir, Part part, Watchdog wd) throws IOException {
        byte[] bytes = part.param("bytecount");
        byte[] files = part.param("filecount");
        byte[] reqs = part.param("requirements");
        if (bytes == null || files == null || reqs == null) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream part lacks bytecount, filecount or requirements");
        }
        return receiveV2(dir, bytes, files, reqs, part.payload(), wd);
    }

    /**
     * Unpacks the payload of a {@code STREAM2} part. Each entry is a kind byte ({@code s} store file, {@code c} cache file), two
     * varints (name length, data length), the name, and the data.
     *
     * @param dir scratch directory to create
     * @param bytecount value of the {@code bytecount} parameter
     * @param filecount value of the {@code filecount} parameter
     * @param requirements value of the {@code requirements} parameter (URL-quoted, comma-separated)
     * @param payload the part payload
     * @param wd checked between entries and chunks
     * @return the unpacked stream
     * @throws IOException as for {@link #receive}
     */
    static StreamStage receiveV2(Path dir, byte[] bytecount, byte[] filecount, byte[] requirements, InputStream payload,
            Watchdog wd) throws IOException {
        long totalBytes = number(bytecount, "bytecount");
        long totalFiles = number(filecount, "filecount");
        String reqText = new String(UrlQuote.unquote(requirements), StandardCharsets.ISO_8859_1);
        SortedSet<String> reqs = parseRequirements(reqText);
        StreamStage st = new StreamStage(dir);
        st.requirements.addAll(reqs);
        try {
            Files.createDirectory(dir);
            long bytes = 0;
            for (long i = 0; i < totalFiles; i++) {
                wd.check();
                int kind = payload.read();
                if (kind < 0) {
                    throw ended("the stream ended before all " + totalFiles + " entries");
                }
                long nameLen = uvarint(payload);
                long dataLen = uvarint(payload);
                if (nameLen > NAME_MAX) {
                    throw new RemoteException(HgErrorKind.BAD_BUNDLE, "a stream entry name is too long");
                }
                byte[] name = readExactly(payload, (int) nameLen, "a stream entry name");
                Action action;
                if (kind == 's') {
                    action = checkStoreName(name);
                } else if (kind == 'c') {
                    checkShape(name);
                    action = Action.SKIP;
                } else {
                    throw new RemoteException(HgErrorKind.BAD_BUNDLE, "a stream entry has an unknown kind");
                }
                if (dataLen < 0 || dataLen > totalBytes - bytes) {
                    throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream entries exceed the declared byte count");
                }
                st.take(action, name, dataLen, payload, wd);
                bytes += dataLen;
            }
            if (bytes != totalBytes) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream entries do not add up to the declared byte count");
            }
            // bytes after the last entry are accepted as Mercurial does (dropped at the end of the part)
            return st;
        } catch (IOException | RuntimeException | Error e) {
            st.discard();
            throw e;
        }
    }

    /**
     * Unpacks the answer of {@code stream_out}: a status line, a line {@code count total-bytes}, then entries (a line
     * {@code name NUL size} followed by the data).
     *
     * @param dir scratch directory to create
     * @param in the answer stream
     * @param requirements requirements advertised by the remote ({@code revlogv1} if none), supplied by the caller
     * @param wd checked between entries and chunks
     * @return the unpacked stream
     * @throws IOException with kind {@code TRANSPORT} if the remote refuses ({@code 1}) or cannot lock ({@code 2}),
     *     {@code PROTOCOL} for a malformed header or entry, {@code BAD_BUNDLE} or {@code UNSUPPORTED_REQUIREMENT} as for
     *     {@link #receive}
     * @implNote Names are decoded by {@link #decodeV1} before the checks.
     */
    static StreamStage receiveV1(Path dir, InputStream in, Set<String> requirements, Watchdog wd) throws IOException {
        SortedSet<String> reqs = new TreeSet<>(requirements);
        checkRequirements(reqs);
        String status = line(in);
        switch (status) {
            case "0" -> { }
            case "1" -> throw new RemoteException(HgErrorKind.TRANSPORT, "the remote does not allow stream clone");
            case "2" -> throw new RemoteException(HgErrorKind.TRANSPORT, "the remote could not lock the repository for stream clone");
            default -> throw new RemoteException(HgErrorKind.PROTOCOL, "the remote answered stream_out with an unknown status");
        }
        String[] head = line(in).split(" ", -1);
        long count;
        long total;
        try {
            if (head.length != 2) {
                throw new NumberFormatException();
            }
            count = Long.parseLong(head[0]);
            total = Long.parseLong(head[1]);
            if (count < 0 || total < 0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a malformed stream_out header");
        }
        StreamStage st = new StreamStage(dir);
        st.requirements.addAll(reqs);
        try {
            Files.createDirectory(dir);
            long bytes = 0;
            for (long i = 0; i < count; i++) {
                wd.check();
                String entry = line(in);
                int nul = entry.indexOf('\0');
                if (nul < 0) {
                    throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a malformed stream_out entry");
                }
                byte[] name = decodeV1(entry.substring(0, nul).getBytes(StandardCharsets.ISO_8859_1));
                long size;
                try {
                    size = Long.parseLong(entry.substring(nul + 1));
                } catch (NumberFormatException e) {
                    throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a malformed stream_out entry size");
                }
                Action action = checkStoreName(name);
                if (size < 0 || size > total - bytes) {
                    throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream entries exceed the declared byte count");
                }
                st.take(action, name, size, in, wd);
                bytes += size;
            }
            if (bytes != total) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream entries do not add up to the declared byte count");
            }
            return st;
        } catch (IOException | RuntimeException | Error e) {
            st.discard();
            throw e;
        }
    }

    /** Returns the unpacked store files in the order received. */
    List<Entry> files() {
        return files;
    }

    /** Replaces the received {@code phaseroots} with one that lists every root of the changelog as {@code secret}; it takes precedence over the phases in the file. */
    void markAllSecret() throws IOException {
        Revlog cl = changelog();
        if (cl == null) {
            return;
        }
        Path f = dir.resolve("secret.f");
        try (OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(f))) {
            for (int r = 0; r < cl.count(); r++) {
                if (cl.p1(r) < 0 && cl.p2(r) < 0) {
                    out.write(("2 " + java.util.HexFormat.of().formatHex(cl.node(r)) + "\n").getBytes(StandardCharsets.US_ASCII));
                }
            }
        }
        files.removeIf(e -> e.logical().equals("phaseroots"));
        files.add(new Entry("phaseroots", f, Files.size(f)));
    }

    /** Opens the unpacked changelog, or returns {@code null} if the stream has none. Used only to read the received changesets. */
    @org.jspecify.annotations.Nullable Revlog changelog() throws IOException {
        Path idx = null;
        Path data = null;
        for (Entry e : files) {
            if (e.logical().equals("00changelog.i")) {
                idx = e.file();
            } else if (e.logical().equals("00changelog.d")) {
                data = e.file();
            }
        }
        if (idx == null) {
            return null;
        }
        return Revlog.open(idx, data != null ? data : dir.resolve("absent.d"));
    }

    /** Returns the requirements announced by the stream (all of them format requirements). */
    SortedSet<String> requirements() {
        return requirements;
    }

    /** Deletes the scratch directory. Safe to call more than once. */
    @Override
    public void close() throws IOException {
        discard();
    }

    // ---- internals ----

    private void discard() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            io.github.search5.hg4j.internal.txn.Recovery.discardScratch(dir);
        } catch (IOException e) {
            // anything left behind is removed by the next cleanup
        }
    }

    private void take(Action action, byte[] name, long size, InputStream in, Watchdog wd) throws IOException {
        String logical = new String(name, StandardCharsets.ISO_8859_1);
        if (action == Action.SKIP) {
            skip(in, size, wd);
            return;
        }
        if (!seen.add(logical)) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream names a file twice");
        }
        Path f = dir.resolve(files.size() + ".f");
        try (OutputStream out = Files.newOutputStream(f)) {
            copy(in, out, size, wd);
        }
        if (logical.equals("phaseroots")) {
            checkPhaseroots(f, size);
        }
        files.add(new Entry(logical, f, size));
    }

    private static void copy(InputStream in, OutputStream out, long size, Watchdog wd) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = size;
        while (left > 0) {
            wd.check();
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw ended("a stream entry ended early (got " + (size - left) + " bytes, expected " + size + ")");
            }
            out.write(buf, 0, n);
            left -= n;
        }
    }

    private static void skip(InputStream in, long size, Watchdog wd) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = size;
        while (left > 0) {
            wd.check();
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) {
                throw ended("a stream entry ended early (got " + (size - left) + " bytes, expected " + size + ")");
            }
            left -= n;
        }
    }

    private static void checkPhaseroots(Path f, long size) throws IOException {
        if (size > PHASEROOTS_MAX) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream phaseroots file is too large");
        }
        String text = Files.readString(f, StandardCharsets.ISO_8859_1);
        if (text.isEmpty()) {
            return;
        }
        if (!text.endsWith("\n")) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream phaseroots file is malformed");
        }
        for (String l : text.substring(0, text.length() - 1).split("\n", -1)) {
            if (!PHASE_LINE.matcher(l).matches()) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream phaseroots file is malformed");
            }
        }
    }

    // ---- names

    /** Checks the shape of a name: non-empty, no NUL, not absolute, and no empty, {@code .}, or {@code ..} component. */
    private static void checkShape(byte[] name) throws RemoteException {
        if (name.length == 0 || name[0] == '/') {
            throw badName();
        }
        int start = 0;
        for (int i = 0; i <= name.length; i++) {
            if (i < name.length && name[i] == 0) {
                throw badName();
            }
            if (i == name.length || name[i] == '/') {
                int n = i - start;
                if (n == 0 || n == 1 && name[start] == '.' || n == 2 && name[start] == '.' && name[start + 1] == '.') {
                    throw badName();
                }
                start = i + 1;
            }
        }
    }

    private static RemoteException badName() {
        return new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream names a file outside the repository store");
    }

    private static Action checkStoreName(byte[] name) throws RemoteException {
        checkShape(name);
        String s = new String(name, StandardCharsets.ISO_8859_1);
        if (FIXED.contains(s)) {
            return Action.STAGE;
        }
        if (NODEMAP.matcher(s).matches()) {
            return Action.SKIP;
        }
        if (s.startsWith("meta/")) {
            throw new RemoteException(HgErrorKind.UNSUPPORTED_REQUIREMENT, "tree manifests in a stream are not supported");
        }
        if (s.startsWith("data/") && (s.endsWith(".i") || s.endsWith(".d"))) {
            String stem = s.substring("data/".length(), s.length() - 2);
            if (!stem.isEmpty() && !stem.endsWith("/")) {
                return Action.STAGE;
            }
        }
        throw badName();
    }

    /** Removes the {@code .hg} suffix that the v1 format appends to directory components ({@code .i.hg}, {@code .d.hg}, {@code .hg.hg}). */
    static byte[] decodeV1(byte[] name) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(name.length);
        int start = 0;
        for (int i = 0; i <= name.length; i++) {
            if (i == name.length) {
                out.write(name, start, i - start);
            } else if (name[i] == '/') {
                int end = i;
                if (hasDirSuffix(name, start, i)) {
                    end = i - 3;
                }
                out.write(name, start, end - start);
                out.write('/');
                start = i + 1;
            }
        }
        return out.toByteArray();
    }

    private static boolean hasDirSuffix(byte[] n, int start, int end) {
        int len = end - start;
        if (len < 5 || n[end - 3] != '.' || n[end - 2] != 'h' || n[end - 1] != 'g') {
            return false;
        }
        if (n[end - 5] == '.' && (n[end - 4] == 'i' || n[end - 4] == 'd')) {
            return true;
        }
        return len >= 6 && n[end - 6] == '.' && n[end - 5] == 'h' && n[end - 4] == 'g';
    }

    // ---- requirements

    private static SortedSet<String> parseRequirements(String text) throws RemoteException {
        SortedSet<String> out = new TreeSet<>();
        for (String r : text.split(",", -1)) {
            if (r.isEmpty()) {
                throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream has a malformed requirements list");
            }
            out.add(r);
        }
        checkRequirements(out);
        return out;
    }

    /** Accepts only format requirements that are needed to read the files, and requires {@code revlogv1}. Unknown ones are rejected before anything is written. */
    private static void checkRequirements(Set<String> reqs) throws RemoteException {
        List<String> unknown = new ArrayList<>();
        for (String r : reqs) {
            if (!StreamClone.isFormatRequirement(r)) {
                unknown.add(r);
            }
        }
        if (!unknown.isEmpty()) {
            throw new RemoteException(HgErrorKind.UNSUPPORTED_REQUIREMENT,
                    "unable to apply stream clone: unsupported format: " + String.join(", ", unknown));
        }
        if (!reqs.contains("revlogv1")) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream does not say it uses the revlogv1 format");
        }
    }

    // ---- low level

    private static RemoteException ended(String message) {
        return new RemoteException(HgErrorKind.BAD_BUNDLE, "stream ended unexpectedly: " + message);
    }

    private static long number(byte[] text, String what) throws RemoteException {
        try {
            long v = Long.parseLong(new String(text, StandardCharsets.ISO_8859_1));
            if (v < 0) {
                throw new NumberFormatException();
            }
            return v;
        } catch (NumberFormatException e) {
            throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream has a bad " + what + " parameter");
        }
    }

    private static long uvarint(InputStream in) throws IOException {
        long v = 0;
        for (int shift = 0; shift <= 63; shift += 7) {
            int b = in.read();
            if (b < 0) {
                throw ended("a length ended early");
            }
            v |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                if (v < 0) {
                    break;
                }
                return v;
            }
        }
        throw new RemoteException(HgErrorKind.BAD_BUNDLE, "the stream has a bad length");
    }

    private static byte[] readExactly(InputStream in, int n, String what) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length < n) {
            throw ended(what + " ended early");
        }
        return b;
    }

    /** Reads one line without its terminating newline; a line that never ends or is longer than 64 KiB is rejected. */
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        while (true) {
            int c = in.read();
            if (c < 0) {
                throw ended("a line ended early");
            }
            if (c == '\n') {
                return o.toString(StandardCharsets.ISO_8859_1);
            }
            if (o.size() >= LINE_MAX) {
                throw new RemoteException(HgErrorKind.PROTOCOL, "the remote sent a line that is too long");
            }
            o.write(c);
        }
    }
}
