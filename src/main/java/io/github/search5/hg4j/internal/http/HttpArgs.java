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
package io.github.search5.hg4j.internal.http;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Parses the arguments of an HTTP request.
 *
 * <p>Arguments come from three places: the query, the {@code X-HgArg-N} headers (joined as far as the numbering is unbroken), and
 * the beginning of the body, as many bytes as {@code X-HgArgs-Post} announces. When {@code X-HgArgs-Post} is greater than 0 the
 * body arguments are used, otherwise the header arguments (never both), and they override same-named query arguments.
 *
 * @apiNote Error mapping: exceeding the size limit is status 413; a non-numeric length or a body shorter than announced is 400.
 *     The three sources are counted together against the limit.
 * @implNote Memory is never allocated according to a declared length: the body is read in chunks of at most 64 KiB, and a
 *     declared length above the limit is refused before reading. The decimal length parser cannot overflow: once the value
 *     exceeds the limit it only checks that the remaining characters are digits.
 */
final class HttpArgs {
    /** Request attribute under which the parsed arguments are kept, so that the write-request check and the command handling share one parse. */
    static final String ATTRIBUTE = "io.github.search5.hg4j.server.http.args";
    private static final long PROTO_HEADER_CAP = 1L << 20;
    private static final byte[] NO_BYTES = new byte[0];

    private HttpArgs() {}

    /** A failure to parse the arguments (status 400 or 413). */
    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;

        Failure(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }
    }

    /** The parse result, success or failure; the value that is kept in the request attribute. */
    record Outcome(@Nullable Map<String, byte[]> args, @Nullable Failure failure) {}

    /** Parses the arguments. A failure is returned in the result and not thrown, because the result is reused within the same request. */
    static Outcome parse(HttpServletRequest req, CmdQuery q, long cap) throws IOException {
        try {
            return new Outcome(parseOrThrow(req, q, cap), null);
        } catch (Failure f) {
            return new Outcome(null, f);
        }
    }

    private static Map<String, byte[]> parseOrThrow(HttpServletRequest req, CmdQuery q, long cap) throws Failure, IOException {
        long query = 0;
        for (Map.Entry<String, byte[]> e : q.args().entrySet()) {
            query += e.getKey().length() + e.getValue().length;
        }
        if (query > cap) {
            throw new Failure(413, "arguments too large");
        }
        byte[] header = joinedHeaders(req, "X-HgArg-", cap - query); // the three sources count together
        long n = 0;
        String post = req.getHeader("X-HgArgs-Post");
        if (post != null) {
            n = decimal(post, cap);
        }
        Map<String, byte[]> chosen;
        if (n > 0) {
            if (n + header.length + query > cap) {
                throw new Failure(413, "arguments too large");
            }
            chosen = FormArgs.parse(readExactly(req.getInputStream(), n));
        } else {
            chosen = FormArgs.parse(header);
        }
        Map<String, byte[]> merged = new LinkedHashMap<>(q.args());
        merged.putAll(chosen);
        return merged;
    }

    /** The {@code X-HgProto-N} headers joined into one text; empty when they are too large. */
    static byte[] protoHeaders(HttpServletRequest req) {
        try {
            return joinedHeaders(req, "X-HgProto-", PROTO_HEADER_CAP);
        } catch (Failure f) {
            return NO_BYTES;
        }
    }

    /** Joins the headers {@code <prefix>1}, {@code <prefix>2}, ... as far as the numbering is unbroken. */
    private static byte[] joinedHeaders(HttpServletRequest req, String prefix, long cap) throws Failure {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 1; ; i++) {
            String v = req.getHeader(prefix + i);
            if (v == null) {
                return out.toByteArray();
            }
            byte[] b = FormArgs.bytesOf(v);
            if (out.size() + (long) b.length > cap) {
                throw new Failure(413, "arguments too large");
            }
            out.writeBytes(b);
        }
    }

    /** A decimal number of 0 or more. Invalid text is 400, a value above the limit is 413 (a very long number cannot wrap around to a small one). */
    private static long decimal(String v, long cap) throws Failure {
        if (v.isEmpty()) {
            throw new Failure(400, "bad length");
        }
        long n = 0;
        boolean big = false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < '0' || c > '9') {
                throw new Failure(400, "bad length");
            }
            if (!big) {
                n = n * 10 + (c - '0');
                if (n > cap) {
                    big = true;
                }
            }
        }
        if (big) {
            throw new Failure(413, "arguments too large");
        }
        return n;
    }

    private static byte[] readExactly(InputStream in, long n) throws Failure {
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(n, 65536));
        byte[] buf = new byte[(int) Math.min(n, 65536)];
        long left = n;
        while (left > 0) {
            int r;
            try {
                r = in.read(buf, 0, (int) Math.min(buf.length, left));
            } catch (IOException e) {
                throw new Failure(400, "short body");
            }
            if (r < 0) {
                throw new Failure(400, "short body");
            }
            out.write(buf, 0, r);
            left -= r;
        }
        return out.toByteArray();
    }
}
