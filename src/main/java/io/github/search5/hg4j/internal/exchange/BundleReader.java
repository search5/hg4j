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
package io.github.search5.hg4j.internal.exchange;

import io.github.search5.hg4j.internal.compress.Bzip2InputStream;
import io.github.search5.hg4j.internal.compress.CompressLimitException;
import io.github.search5.hg4j.internal.compress.ZlibInputStream;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import io.github.search5.hg4j.internal.compress.ZstdSingleFrameInput;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Reads one bundle stream: the HG10 and HG20 framing, compression, parts and interrupt parts. The stream is read once, front to
 * back; the whole bundle is never collected in memory, and every length field is checked as soon as it is read. Every
 * rejection is a {@link BundleException}.
 *
 * @implNote A bundle2 payload is un-framed lazily through an {@link InputStream}; only callers that ask for it collect a
 *     payload in memory (see {@link Part#payloadBytes(long)}), bounded by {@link ExchangeLimits}. Exceeding a limit raises
 *     {@code LIMIT}; the reader writes nothing to disk.
 */
public final class BundleReader implements Closeable {
    /** Bundle kind. */
    public enum Kind { BUNDLE1, BUNDLE2 }

    private final ExchangeLimits limits;
    private final InputStream source;
    private Kind kind;
    private String bundle1Compression = "";
    private InputStream body;
    private List<StreamParam> streamParams = List.of();
    private boolean raw;
    private @Nullable InterruptListener listener;
    private long memoryUsed;
    private int partCount;
    private @Nullable Part current;
    private boolean ended;
    /** Whether the body is the raw stream with no compression (so no trailing-checksum check is needed). */
    private boolean plainBody;

    private BundleReader(InputStream source, ExchangeLimits limits) {
        this.source = source;
        this.limits = limits;
        this.kind = Kind.BUNDLE2;
        this.body = source;
    }

    /** Decides the kind from the first four bytes; reads the compression name for bundle1, or the stream parameters and compression for bundle2. */
    public static BundleReader open(InputStream in, ExchangeLimits limits) throws IOException {
        BundleReader r = new BundleReader(in, limits);
        try {
            r.start();
            r.limitInflated();
        } catch (BundleException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw map(e);
        }
        return r;
    }

    /** Returns every part as it is, without part-level rejection or filtering (used for dumping). */
    public BundleReader raw() {
        this.raw = true;
        return this;
    }

    public BundleReader onInterrupt(InterruptListener l) {
        this.listener = l;
        return this;
    }

    public Kind kind() {
        return kind;
    }

    /** Compression name of a bundle1 ({@code UN}, {@code GZ}, {@code BZ}). */
    public String bundle1Compression() {
        return bundle1Compression;
    }

    /** The decompressed changegroup (version 01) stream of a bundle1. */
    public InputStream bundle1Body() {
        return body;
    }

    public List<StreamParam> streamParams() {
        return streamParams;
    }

    // ---- start ----

    private void start() throws IOException {
        byte[] magic = readFully(source, 4);
        String m = new String(magic, StandardCharsets.ISO_8859_1);
        if (m.equals("HG10")) {
            kind = Kind.BUNDLE1;
            byte[] alg = readFully(source, 2);
            String a = new String(alg, StandardCharsets.ISO_8859_1);
            bundle1Compression = a;
            switch (a) {
                case "UN" -> body = source;
                case "GZ" -> body = new Mapped(new ZlibInputStream(source));
                case "BZ" -> body = new Mapped(new Bzip2InputStream(
                        new SequenceInputStream(new ByteArrayInputStream(alg), source)));
                default -> throw new BundleException(BundleException.Reason.FORMAT, "unknown bundle1 compression");
            }
        } else if (m.equals("HG20")) {
            kind = Kind.BUNDLE2;
            long plen = u32(source);
            if (plen > limits.maxStreamParams()) {
                throw new BundleException(BundleException.Reason.FORMAT, "bad stream parameter size");
            }
            byte[] blob = readFully(source, (int) plen);
            String compression = parseStreamParams(blob);
            body = switch (compression) {
                case "", "UN" -> source;
                case "GZ" -> new Mapped(new ZlibInputStream(source));
                case "BZ" -> new Mapped(new Bzip2InputStream(source));
                case "ZS" -> new Mapped(ZstdCodec.DEFAULT.decompress(
                        new ZstdSingleFrameInput(source, limits.maxZstdWindowLog()), limits.maxZstdWindowLog()));
                default -> throw new BundleException(BundleException.Reason.UNSUPPORTED_SPARAM, "Compression");
            };
        } else {
            throw new BundleException(BundleException.Reason.FORMAT, m.startsWith("HG") && magic[2] >= 0x20 && magic[2] < 0x7f
                    && magic[3] >= 0x20 && magic[3] < 0x7f ? "unknown bundle version " + m.substring(2) : "not a Mercurial bundle");
        }
    }

    /** If a decompressed-size limit is set (the push-receive {@code inflatedMaxBytes}), counts bytes as they are read and rejects at the moment it is exceeded. */
    private void limitInflated() {
        plainBody = body == source;
        long max = limits.maxInflated();
        if (max != Long.MAX_VALUE) {
            body = new Counted(body, max);
        }
    }

    private String parseStreamParams(byte[] blob) throws BundleException {
        List<StreamParam> list = new ArrayList<>();
        String compression = "";
        if (blob.length > 0) {
            int start = 0;
            for (int i = 0; i <= blob.length; i++) {
                if (i < blob.length && blob[i] != ' ') {
                    continue;
                }
                byte[] item = Arrays.copyOfRange(blob, start, i);
                start = i + 1;
                int eq = -1;
                for (int j = 0; j < item.length; j++) {
                    if (item[j] == '=') {
                        eq = j;
                        break;
                    }
                }
                byte[] name = UrlQuote.unquote(eq < 0 ? item : Arrays.copyOfRange(item, 0, eq));
                byte[] value = eq < 0 ? new byte[0] : UrlQuote.unquote(Arrays.copyOfRange(item, eq + 1, item.length));
                if (name.length == 0 || !isLetter(name[0])) {
                    throw new BundleException(BundleException.Reason.FORMAT, "bad stream parameter name");
                }
                list.add(new StreamParam(name, value, eq >= 0));
                String n = new String(name, StandardCharsets.ISO_8859_1);
                if (n.equalsIgnoreCase("compression")) {
                    compression = new String(value, StandardCharsets.ISO_8859_1);
                } else if (name[0] >= 'A' && name[0] <= 'Z') {
                    throw new BundleException(BundleException.Reason.UNSUPPORTED_SPARAM, n);
                }
            }
        }
        this.streamParams = List.copyOf(list);
        return compression;
    }

    private static boolean isLetter(byte b) {
        return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z';
    }

    // ---- parts ----

    /** Next part, or null at the end marker. The unread payload of the previous part is skipped. An unknown advisory part is skipped; an unknown mandatory part is rejected. */
    public @Nullable Part nextPart() throws IOException {
        if (kind != Kind.BUNDLE2) {
            throw new IllegalStateException("not a bundle2");
        }
        try {
            while (true) {
                if (ended) {
                    return null;
                }
                Part prev = current;
                if (prev != null) {
                    drain(prev.payload());
                    current = null;
                }
                long hl = u32(body);
                if (hl == 0) {
                    ended = true;
                    return null;
                }
                Part p = readPart(hl, false);
                if (!raw) {
                    if (!PartCatalog.isKnown(p.kind())) {
                        if (p.mandatory()) {
                            throw new BundleException(BundleException.Reason.UNSUPPORTED_PART, p.kind());
                        }
                        drain(p.payload());
                        continue;
                    }
                    List<String> unknown = new ArrayList<>();
                    for (PartParam pp : p.params()) {
                        String key = new String(pp.key(), StandardCharsets.ISO_8859_1);
                        if (pp.mandatory() && !PartCatalog.knowsParam(p.kind(), key)) {
                            unknown.add(key);
                        }
                    }
                    if (!unknown.isEmpty()) {
                        unknown.sort(null);
                        throw new BundleException(BundleException.Reason.UNSUPPORTED_PARAM,
                                p.kind() + " " + String.join(",", unknown));
                    }
                }
                current = p;
                return p;
            }
        } catch (BundleException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw map(e);
        }
    }

    /**
     * Reads the trailer of the compressed stream (checksum and the like) after the end marker to confirm that it is intact.
     * Call it before applying anything, so that a truncated file is not accepted. Does nothing for an uncompressed file.
     */
    public void verifyEnd() throws IOException {
        if (plainBody) {
            return;
        }
        try {
            body.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (BundleException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw map(e);
        }
    }

    /** Consumes the remaining parts up to the end marker (the leftover bytes of a rejected request). Unknown parts are read past without being filtered. */
    public void drainRemaining() throws IOException {
        if (kind == Kind.BUNDLE1) {
            drain(body);
            return;
        }
        boolean was = raw;
        raw = true;
        try {
            while (nextPart() != null) {
                // skip it
            }
        } finally {
            raw = was;
        }
    }

    private Part readPart(long headerLength, boolean interrupted) throws IOException {
        if (++partCount > limits.maxParts()) {
            throw new BundleException(BundleException.Reason.LIMIT, "too many parts in the bundle");
        }
        if (headerLength > limits.maxPartHeader()) {
            throw new BundleException(BundleException.Reason.FORMAT, "bad part header size");
        }
        byte[] h = readFully(body, (int) headerLength);
        int pos = 0;
        int nl = h[pos++] & 0xff;
        if (pos + nl + 6 > h.length) {
            throw new BundleException(BundleException.Reason.FORMAT, "part header is too short");
        }
        byte[] name = Arrays.copyOfRange(h, pos, pos + nl);
        pos += nl;
        long id = ((h[pos] & 0xffL) << 24) | ((h[pos + 1] & 0xffL) << 16) | ((h[pos + 2] & 0xffL) << 8) | (h[pos + 3] & 0xffL);
        pos += 4;
        int m = h[pos++] & 0xff;
        int a = h[pos++] & 0xff;
        int total = m + a;
        if (pos + total * 2 > h.length) {
            throw new BundleException(BundleException.Reason.FORMAT, "part header is too short");
        }
        int[] ks = new int[total];
        int[] vs = new int[total];
        for (int i = 0; i < total; i++) {
            ks[i] = h[pos++] & 0xff;
            vs[i] = h[pos++] & 0xff;
        }
        List<PartParam> params = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < total; i++) {
            if (pos + ks[i] + vs[i] > h.length) {
                throw new BundleException(BundleException.Reason.FORMAT, "part header is too short");
            }
            byte[] k = Arrays.copyOfRange(h, pos, pos + ks[i]);
            pos += ks[i];
            byte[] v = Arrays.copyOfRange(h, pos, pos + vs[i]);
            pos += vs[i];
            if (!seen.add(new String(k, StandardCharsets.ISO_8859_1))) {
                throw new BundleException(BundleException.Reason.FORMAT, "duplicate part parameter");
            }
            params.add(new PartParam(i < m, k, v));
        }
        // bytes left in the header after the name and parameters are ignored
        return new Part(this, name, id, params, interrupted, new PayloadStream(interrupted));
    }

    /** Per-part limit for parts collected in memory (the {@code memoryPartMaxBytes} limit). */
    long memoryPartMax() {
        return limits.maxMemoryPart();
    }

    void charge(long bytes) throws BundleException {
        memoryUsed += bytes;
        if (memoryUsed > limits.maxMemoryTotal()) {
            throw new BundleException(BundleException.Reason.LIMIT, "in-memory parts exceed the total limit");
        }
    }

    /** Un-frames a part payload from its chunks. A chunk size of -1 marks an interrupt part. */
    private final class PayloadStream extends InputStream {
        private final boolean nested;
        private long left;
        /** Declared size of the chunk being read (used in the truncation message). */
        private long chunk;
        private boolean done;

        PayloadStream(boolean nested) {
            this.nested = nested;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (!done && left == 0) {
                int size = (int) i32(body);
                if (size == 0) {
                    done = true;
                } else if (size == -1) {
                    if (nested) {
                        throw new BundleException(BundleException.Reason.FORMAT, "nested interrupt");
                    }
                    interrupt();
                } else if (size < 0) {
                    throw new BundleException(BundleException.Reason.FORMAT, "bad chunk size");
                } else {
                    left = size;
                    chunk = size;
                }
            }
            if (done) {
                return -1;
            }
            int n = body.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                // two spaces before "got" are intentional (same text as Mercurial 7.2)
                throw new BundleException(BundleException.Reason.TRUNCATED,
                        "stream ended unexpectedly  (got " + (chunk - left) + " bytes, expected " + chunk + ")");
            }
            left -= n;
            return n;
        }
    }

    private void interrupt() throws IOException {
        long hl = u32(body);
        if (hl == 0) {
            return; // empty interrupt: treat as nothing and continue the original chunk
        }
        Part p = readPart(hl, true);
        String kind = p.kind();
        if (raw) {
            InterruptListener l = listener;
            if (l != null) {
                l.interrupt(p);
            }
            drain(p.payload());
            return;
        }
        if (kind.equals("error:abort")) {
            byte[] msg = p.param("message");
            throw new BundleException(BundleException.Reason.REMOTE_ABORT,
                    msg == null ? "" : new String(msg, StandardCharsets.ISO_8859_1));
        }
        if (kind.equals("output")) {
            InterruptListener l = listener;
            if (l != null) {
                l.interrupt(p);
            }
            drain(p.payload());
            return;
        }
        if (PartCatalog.isKnown(kind)) {
            // an interrupt must not apply a changegroup while another part is being applied
            throw new BundleException(BundleException.Reason.FORMAT, "part not allowed in interrupt");
        }
        if (p.mandatory()) {
            throw new BundleException(BundleException.Reason.UNSUPPORTED_PART, kind);
        }
        drain(p.payload());
    }

    // ---- reading bytes ----

    private static void drain(InputStream in) throws IOException {
        byte[] buf = new byte[8192];
        while (in.read(buf) >= 0) {
            // discard
        }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[Math.min(n, 1 << 16)];
        if (n <= b.length) {
            readInto(in, b, n);
            return b.length == n ? b : Arrays.copyOf(b, n);
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 16);
        long left = n;
        while (left > 0) {
            int k = (int) Math.min(left, b.length);
            readInto(in, b, k);
            out.write(b, 0, k);
            left -= k;
        }
        return out.toByteArray();
    }

    private static void readInto(InputStream in, byte[] b, int n) throws IOException {
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) {
                throw new BundleException(BundleException.Reason.TRUNCATED,
                        "stream ended unexpectedly (got " + off + " bytes, expected " + n + ")");
            }
            off += r;
        }
    }

    private static long u32(InputStream in) throws IOException {
        byte[] b = readFully(in, 4);
        long v = ((b[0] & 0xffL) << 24) | ((b[1] & 0xffL) << 16) | ((b[2] & 0xffL) << 8) | (b[3] & 0xffL);
        if (v >= (1L << 31)) {
            throw new BundleException(BundleException.Reason.FORMAT, "length is too large");
        }
        return v;
    }

    private static long i32(InputStream in) throws IOException {
        byte[] b = readFully(in, 4);
        return ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
    }

    private static BundleException map(Exception e) {
        if (e instanceof BundleException be) {
            return be;
        }
        if (e instanceof EOFException) {
            return new BundleException(BundleException.Reason.TRUNCATED, "stream ended unexpectedly");
        }
        if (e instanceof CompressLimitException) {
            return new BundleException(BundleException.Reason.LIMIT, "compressed stream exceeds a limit");
        }
        return new BundleException(BundleException.Reason.FORMAT, "bad compressed data");
    }

    /** Counts bytes read and rejects with {@code LIMIT} when the limit is exceeded. */
    private static final class Counted extends FilterInputStream {
        private final long max;
        private long seen;

        Counted(InputStream in, long max) {
            super(in);
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                seen += n;
                if (seen > max) {
                    throw new BundleException(BundleException.Reason.LIMIT, "inflated body exceeds the limit");
                }
            }
            return n;
        }
    }

    /** Converts decompressor errors into format rejections. */
    private static final class Mapped extends FilterInputStream {
        Mapped(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            try {
                return in.read(b, off, len);
            } catch (BundleException e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                throw map(e);
            }
        }
    }

    @Override
    public void close() throws IOException {
        source.close();
    }
}
