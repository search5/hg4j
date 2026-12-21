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
package io.github.search5.hg4j.internal.sig;

import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SigLine.State;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.function.Consumer;

/**
 * Line parser for {@code .hgsigs} and {@code .hg/localsigs}. It is an {@link OutputStream} that splits what is written into
 * lines, so the same code serves reading a file as a stream and receiving repository content pushed by a producer.
 *
 * @apiNote Not thread safe. Call {@link #finish()} after the last byte so that a final line without a newline is parsed.
 * @implNote A line holds at most {@link #MAX_LINE} bytes; the rest of a longer line is discarded and the line is reported as
 *     {@code TOO_LONG}, so heap use per parser is bounded. Parsing never throws on bad content: each line is reported with a
 *     {@link SigLine.State}.
 */
public final class SigLineParser extends OutputStream {
    /** Maximum number of bytes kept for one line. */
    public static final int MAX_LINE = 64 * 1024;

    private final boolean local;
    /** {@code .hgsigs} also ends a line at a lone {@code \r} (observed in Mercurial 7.2); {@code .hg/localsigs} ends lines at {@code \n} only. */
    private final boolean splitOnCr;
    /** After a line ended by {@code \r}, an immediately following {@code \n} belongs to the same line end ({@code \r\n}). */
    private boolean afterCr;
    private final Consumer<SigLine> sink;
    private final byte[] line = new byte[MAX_LINE + 2];
    private int used;
    private long raw;
    private int last = -1;
    private int number;

    /**
     * Creates a parser.
     *
     * @param kind which file is parsed; decides the line-end rules and whether blank lines count in line numbers
     * @param sink receives each parsed line, in order
     */
    public SigLineParser(SigFileKind kind, Consumer<SigLine> sink) {
        this.local = kind == SigFileKind.LOCALSIGS;
        this.splitOnCr = !local;
        this.sink = sink;
    }

    /**
     * Feeds one byte.
     *
     * @param b the byte (low eight bits)
     */
    @Override
    public void write(int b) {
        if (splitOnCr) {
            boolean joined = afterCr && b == '\n';
            afterCr = b == '\r';
            if (joined) {
                return;
            }
            if (b == '\r') {
                endLine();
                return;
            }
        }
        if (b == '\n') {
            endLine();
            return;
        }
        raw++;
        last = b & 0xff;
        if (used < line.length) {
            line[used++] = (byte) b;
        }
    }

    @Override
    public void write(byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) {
            write(b[i]);
        }
    }

    /** Marks the end of input; parses the last line even when it has no newline. */
    public void finish() {
        if (raw > 0) {
            endLine();
        }
    }

    private void endLine() {
        long len = raw;
        int cr = last == '\r' ? 1 : 0;
        boolean overflow = len - cr > MAX_LINE;
        int n = used;
        if (!overflow && cr == 1) {
            n--;
        }
        raw = 0;
        last = -1;
        if (!overflow && n == 0) {
            used = 0;
            if (local) {
                number++; // in localsigs a blank line is counted in the numbering and skipped
            }
            return;
        }
        number++;
        sink.accept(analyze(number, line, n, overflow));
    }

    private SigLine analyze(int no, byte[] b, int n, boolean overflow) {
        SigLine out = doAnalyze(no, b, Math.min(n, MAX_LINE), overflow);
        used = 0;
        return out;
    }

    private static SigLine doAnalyze(int no, byte[] b, int n, boolean overflow) {
        int a = indexOf(b, 0, n);
        int c = a < 0 ? -1 : indexOf(b, a + 1, n);
        String node = a < 0 ? new String(b, 0, n, StandardCharsets.ISO_8859_1) : new String(b, 0, a, StandardCharsets.ISO_8859_1);
        String version = a < 0 ? "" : c < 0 ? new String(b, a + 1, n - a - 1, StandardCharsets.ISO_8859_1)
                : new String(b, a + 1, c - a - 1, StandardCharsets.ISO_8859_1);
        byte[] none = new byte[0];
        if (overflow) {
            return new SigLine(no, node, version, none, null, State.TOO_LONG);
        }
        if (c < 0) {
            return new SigLine(no, node, version, none, null, State.TOO_FEW_FIELDS);
        }
        byte[] text = signingText(node);
        if (text == null) {
            return new SigLine(no, node, version, none, null, State.BAD_NODE_FIELD);
        }
        if (!"0".equals(version)) {
            return new SigLine(no, node, version, none, text, State.UNKNOWN_VERSION);
        }
        byte[] sig = base64(b, c + 1, n);
        if (sig == null) {
            return new SigLine(no, node, version, none, text, State.BAD_BASE64);
        }
        if (sig.length == 0) {
            return new SigLine(no, node, version, sig, text, State.EMPTY_SIGNATURE);
        }
        return new SigLine(no, node, version, sig, text, State.OK);
    }

    /** Text to sign for a node field: 40 lower-case hex digits plus a newline, or {@code null} if the field is not 40 hex digits. */
    static byte[] signingText(String node) {
        if (node.length() != 40) {
            return null;
        }
        for (int i = 0; i < 40; i++) {
            if (!HexFormat.isHexDigit(node.charAt(i))) {
                return null;
            }
        }
        return (node.toLowerCase(java.util.Locale.ROOT) + "\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static int indexOf(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] == ' ') {
                return i;
            }
        }
        return -1;
    }

    /**
     * Lenient base64 decoder for the signature field.
     *
     * @implNote Characters outside the base64 alphabet are ignored, and {@code =} is skipped while collecting data. The input
     *     is invalid ({@code null}) if the number of data characters is one more than a multiple of four, or if the padding
     *     after the last data character is shorter than needed.
     */
    static byte[] base64(byte[] b, int from, int to) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int acc = 0;
        int bits = 0;
        int data = 0;
        int pad = 0;
        for (int i = from; i < to; i++) {
            int ch = b[i];
            int v;
            if (ch >= 'A' && ch <= 'Z') {
                v = ch - 'A';
            } else if (ch >= 'a' && ch <= 'z') {
                v = ch - 'a' + 26;
            } else if (ch >= '0' && ch <= '9') {
                v = ch - '0' + 52;
            } else if (ch == '+') {
                v = 62;
            } else if (ch == '/') {
                v = 63;
            } else if (ch == '=') {
                pad++;
                continue;
            } else {
                continue;
            }
            pad = 0;
            data++;
            acc = (acc << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((acc >> bits) & 0xff);
                acc &= (1 << bits) - 1;
            }
        }
        if (data == 0) {
            return new byte[0];
        }
        if (data % 4 == 1 || pad < (4 - data % 4) % 4) {
            return null;
        }
        return out.toByteArray();
    }
}
