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
package io.github.search5.hg4j.internal.revlog;

import io.github.search5.hg4j.internal.common.DeclaredBuffer;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads file contents from a filelog {@link Revlog}: strips the metadata header, understands LFS pointers and handles
 * censored revisions.
 *
 * <p>If the stored text starts with the two bytes {@code \1\n}, the header runs up to the next {@code \1\n} and the file
 * content follows it. The header holds {@code key: value} lines such as {@code copy} and {@code copyrev}. Instances are
 * immutable and as thread safe as the underlying {@link Revlog}.
 *
 * @apiNote A censored revision raises {@code CENSORED} unless the policy is {@code ignore}, in which case its content is
 *     empty. A revision stored externally (LFS) is returned as the pointer text, not as the large file.
 * @implNote The header is limited to 16 MiB so that a hostile or damaged file cannot make the reader buffer the whole
 *     text while looking for the end marker; a longer header is {@code CORRUPT}. The limit is checked before the end
 *     marker is accepted.
 */
public final class Filelog {
    /** Longest accepted header (start marker through end marker), in bytes. */
    private static final int MAX_HEADER = 16 << 20;

    private final Revlog revlog;
    private final boolean ignoreCensored;

    private Filelog(Revlog revlog, boolean ignoreCensored) {
        this.revlog = revlog;
        this.ignoreCensored = ignoreCensored;
    }

    /**
     * Wraps a revlog.
     *
     * @param revlog the filelog revlog
     * @param ignoreCensored {@code true} if {@code censor.policy} is {@code ignore}: censored revisions then read as empty
     *     instead of failing
     * @return the filelog reader
     */
    public static Filelog of(Revlog revlog, boolean ignoreCensored) {
        return new Filelog(revlog, ignoreCensored);
    }

    /**
     * Returns the underlying revlog.
     *
     * @return the revlog this reader was created for
     */
    public Revlog revlog() {
        return revlog;
    }

    private void censorCheck(int rev) throws IOException {
        if ((revlog.flags(rev) & Revlog.FLAG_CENSORED) != 0 && !ignoreCensored) {
            throw new RepoFormatException(HgErrorKind.CENSORED,
                    "censored node: " + HexFormat.of().formatHex(revlog.node(rev)).substring(0, 12));
        }
    }

    /**
     * Reads the file content of a revision without its metadata header.
     *
     * @param rev revision number
     * @return the content; empty for a censored revision when censoring is ignored; the pointer text for an LFS revision
     * @throws RepoFormatException {@code CENSORED} for a censored revision (policy not {@code ignore}); {@code CORRUPT} for
     *     a damaged revlog, an unterminated or over-long header, or a failed node check
     * @throws IOException on a read failure
     * @throws IndexOutOfBoundsException if {@code rev} is out of range
     */
    public byte[] content(int rev) throws IOException {
        // the declared length is only a hint: grow with the data actually read; no extra copy at the end when it matches (peak heap)
        DeclaredBuffer out = new DeclaredBuffer(revlog.fullLength(rev));
        content(rev, out);
        return out.toByteArray();
    }

    /**
     * Reads the same content as {@link #content(int)}, going through a text cache.
     *
     * <p>Reading revisions in ascending order then does not rebuild each delta chain from the start. Censored and
     * externally stored revisions bypass the cache and are read with {@link #content(int)}.
     *
     * @param rev revision number
     * @param cache cache that holds the decoded texts of earlier revisions; used by one thread at a time
     * @return the content without header; the array may be a fresh copy or, when the revision has no header, the cached
     *     array itself, so the caller must not modify it
     * @throws RepoFormatException as for {@link #content(int)}
     * @throws IOException on a read failure
     * @apiNote Holds the whole text in memory; the caller checks the size first and streams large files with
     *     {@link #content(int, OutputStream)}.
     */
    public byte[] contentCached(int rev, Revlog.TextCache cache) throws IOException {
        int flags = revlog.flags(rev);
        if ((flags & (Revlog.FLAG_CENSORED | Revlog.FLAG_EXTSTORED)) != 0) {
            return content(rev);
        }
        byte[] raw = revlog.rawTextCached(rev, cache);
        if (raw.length < 2 || !marker(raw, 0)) {
            return raw;
        }
        for (int i = 2; i + 1 < raw.length; i++) {
            if (marker(raw, i)) {
                tooLong(i + 2);
                return Arrays.copyOfRange(raw, i + 2, raw.length);
            }
        }
        throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is not terminated");
    }

    /**
     * Streams the file content of a revision without its metadata header.
     *
     * @param rev revision number
     * @param out destination; not closed
     * @return the number of content bytes written (zero for a censored revision with the {@code ignore} policy)
     * @throws RepoFormatException as for {@link #content(int)}
     * @throws IOException on a read or write failure
     * @apiNote The node check runs after the last byte was written, so on a {@code CORRUPT} failure the caller has
     *     already received the data and must discard it.
     */
    public long content(int rev, OutputStream out) throws IOException {
        int flags = revlog.flags(rev);
        if ((flags & Revlog.FLAG_CENSORED) != 0) {
            censorCheck(rev);
            return 0;
        }
        if ((flags & Revlog.FLAG_EXTSTORED) != 0) {
            return revlog.rawText(rev, out);
        }
        HeaderStrip strip = new HeaderStrip(out);
        revlog.rawText(rev, strip);
        strip.finish();
        return strip.passed;
    }

    /**
     * Reads the metadata header of a revision.
     *
     * @param rev revision number
     * @return the header keys and values in file order (decoded as UTF-8); empty if there is no header, the revision is
     *     censored, or an LFS pointer is larger than 1 MiB. For an LFS revision the {@code copy} and {@code copyrev}
     *     values come from the {@code x-hg-copy} and {@code x-hg-copyrev} lines of the pointer.
     * @throws RepoFormatException {@code CORRUPT} for a header that is not terminated, too long, or has a line without
     *     {@code ": "}
     * @throws IOException on a read failure
     * @implNote Only the leading part of the stored text is reconstructed (see {@link #probeHead}), so the cost follows
     *     the header length, not the delta chain or the file size. The node is not verified here; reading the content does
     *     that.
     */
    public Map<String, String> metadata(int rev) throws IOException {
        int flags = revlog.flags(rev);
        if ((flags & Revlog.FLAG_CENSORED) != 0) {
            return Map.of();
        }
        if ((flags & Revlog.FLAG_EXTSTORED) != 0) {
            // do not gather a stored text of arbitrary length produced by someone else
            return revlog.fullLength(rev) > (1 << 20) ? Map.of() : lfsMetadata(revlog.rawText(rev));
        }
        // only the header is needed, so collect just the leading bytes
        HeaderOnly head = new HeaderOnly();
        try {
            probeHead(revlog, rev, head);
        } catch (HeaderOnly.Done done) {
            // header complete; the rest is not verified here (the node check happens when content is read)
        }
        return parseHeader(head.headerBytes());
    }

    /**
     * Feeds a growing prefix of the stored text into a sink so the caller can decide where the header ends.
     *
     * <p>If the sink throws to stop, the exception propagates; if it never stops, the method returns after the whole text
     * was fed.
     *
     * @param rl the revlog
     * @param rev revision number
     * @param sink receives each byte once, in order; may throw to stop the feeding
     * @throws IOException on a read failure or when the sink throws
     * @implNote The prefix limit starts at 4096 bytes and grows by a factor of four, re-reading the prefix with
     *     {@link Revlog#rawPrefix}. The full text is never rebuilt, so the cost follows the prefix length even for a long
     *     delta chain. A revlog without a declared text length (version 0) is streamed whole with {@code rawText}.
     */
    public static void probeHead(Revlog rl, int rev, OutputStream sink) throws IOException {
        int total = rl.fullLength(rev);
        if (total < 0) {
            rl.rawText(rev, sink);
            return;
        }
        int limit = 4096;
        int fed = 0;
        while (true) {
            byte[] p = rl.rawPrefix(rev, limit);
            if (p.length > fed) {
                sink.write(p, fed, p.length - fed);
                fed = p.length;
            }
            if (fed >= total || p.length < Math.min(limit, total)) {
                return;
            }
            limit = (int) Math.min((long) limit * 4, Integer.MAX_VALUE - 8);
        }
    }

    private static Map<String, String> lfsMetadata(byte[] pointer) {
        Map<String, String> out = new LinkedHashMap<>();
        String text = new String(pointer, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            if (line.startsWith("x-hg-copy ")) {
                out.put("copy", line.substring("x-hg-copy ".length()));
            } else if (line.startsWith("x-hg-copyrev ")) {
                out.put("copyrev", line.substring("x-hg-copyrev ".length()));
            }
        }
        return out;
    }

    /** Parses the bytes between the markers ({@code key: value} lines) into a map; {@code null} means no header. */
    private static Map<String, String> parseHeader(byte[] inner) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (inner == null || inner.length == 0) {
            return out;
        }
        String text = new String(inner, StandardCharsets.UTF_8);
        int start = 0;
        while (start < text.length()) {
            int nl = text.indexOf('\n', start);
            String line = nl < 0 ? text.substring(start) : text.substring(start, nl);
            start = nl < 0 ? text.length() : nl + 1;
            if (line.isEmpty()) {
                continue;
            }
            int sep = line.indexOf(": ");
            if (sep < 0) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, "malformed filelog metadata");
            }
            out.put(line.substring(0, sep), line.substring(sep + 2));
        }
        return out;
    }

    /** Rejects a header (start marker through end marker) above the limit; checked even if the end marker was found in the same write. */
    private static void tooLong(int headerBytes) throws RepoFormatException {
        if (headerBytes > MAX_HEADER) {
            throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is too long");
        }
    }

    private static boolean marker(byte[] b, int i) {
        return b[i] == 1 && b[i + 1] == '\n';
    }

    /** Collects the leading bytes and stops the feeding with {@link Done} once the header end or its absence is known. */
    private static final class HeaderOnly extends OutputStream {
        static final class Done extends IOException {
            private static final long serialVersionUID = 1L;

            Done() {
                super("header read");
            }
        }

        private byte[] buf = new byte[512];
        private int len;
        private int end = -1;
        private boolean none;

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            if (end >= 0 || none) {
                throw new Done();
            }
            if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
            System.arraycopy(b, off, buf, len, n);
            len += n;
            if (len >= 2 && !marker(buf, 0)) {
                none = true;
                throw new Done();
            }
            if (len >= 4) {
                for (int i = 2; i + 1 < len; i++) {
                    if (marker(buf, i)) {
                        tooLong(i + 2);
                        end = i;
                        throw new Done();
                    }
                }
            }
            tooLong(len);
        }

        /** Bytes between the markers, or {@code null} if there is no header. */
        byte[] headerBytes() throws IOException {
            if (none || len < 2) {
                return null;
            }
            if (end < 0) {
                throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is not terminated");
            }
            return Arrays.copyOfRange(buf, 2, end);
        }
    }

    /** Drops the header and passes only the content on to the underlying stream. */
    private static final class HeaderStrip extends OutputStream {
        private final OutputStream out;
        private byte[] buf = new byte[512];
        private int len;
        /** 0: undecided and still buffering; non-zero: decided, bytes pass straight through. */
        private int state;
        long passed;

        HeaderStrip(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int n) throws IOException {
            if (state != 0) {
                out.write(b, off, n);
                passed += n;
                return;
            }
            if (len + n > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + n));
            }
            System.arraycopy(b, off, buf, len, n);
            len += n;
            if (len >= 2 && !marker(buf, 0)) {
                flushBuffered(0);
                return;
            }
            for (int i = 2; i + 1 < len; i++) {
                if (marker(buf, i)) {
                    tooLong(i + 2);
                    flushBuffered(i + 2);
                    return;
                }
            }
            tooLong(len);
        }

        private void flushBuffered(int from) throws IOException {
            state = 1;
            out.write(buf, from, len - from);
            passed += len - from;
            buf = null;
        }

        void finish() throws IOException {
            if (state == 0) {
                if (len >= 2) {
                    throw new RepoFormatException(HgErrorKind.CORRUPT, "filelog metadata header is not terminated");
                }
                flushBuffered(0);
            }
        }
    }
}
