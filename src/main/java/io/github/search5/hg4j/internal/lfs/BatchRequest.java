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
package io.github.search5.hg4j.internal.lfs;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Parser for the body of an LFS batch request. The body is one UTF-8 JSON object, validated to its end while it is read.
 *
 * <p>Only the needed values are collected: {@code operation}, {@code transfers} (must be an array containing {@code "basic"}),
 * and {@code objects} (an empty list when absent; each element has a 64 lower-case hex digit {@code oid} and an integer
 * {@code size} from 0 to 2^63-1). The value of an unknown key is validated and discarded.
 *
 * @apiNote Every defect is reported as {@link Rejected} with an HTTP status: 400 for a malformed or invalid body, 413 when the
 *     body is larger than the byte limit. Nesting deeper than {@link #MAX_DEPTH} is rejected, so no body can cause a
 *     {@code StackOverflowError}.
 * @implNote The parser is a recursive-descent reader over a UTF-8 decoder that reports malformed input; since recursion is
 *     bounded by {@link #MAX_DEPTH}, call depth stays small. Strings longer than 1024 characters are truncated while read and
 *     returned as an unmatchable marker value, so one long string cannot fill the heap.
 */
public final class BatchRequest {
    /** Maximum nesting depth of values; the top-level object has depth 1. */
    public static final int MAX_DEPTH = 64;

    /**
     * One requested object.
     *
     * @param oid SHA-256 object id as 64 lower-case hex digits
     * @param size object size in bytes, from 0 to 2^63-1
     */
    public record Item(String oid, long size) {}

    /** Why the request cannot be handled, together with the HTTP status to answer with. */
    public static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        /** HTTP status to answer with. */
        private final int status;

        Rejected(int status, String message) {
            super(message, null, false, false);
            this.status = status;
        }

        /**
         * Returns the HTTP status.
         *
         * @return 400 for a bad body, 413 for a body over the limit
         */
        public int status() {
            return status;
        }
    }

    private final boolean upload;
    private final List<Item> objects;

    private BatchRequest(boolean upload, List<Item> objects) {
        this.upload = upload;
        this.objects = objects;
    }

    /**
     * Tells which operation was requested.
     *
     * @return {@code true} for {@code upload}, {@code false} for {@code download}
     */
    public boolean upload() {
        return upload;
    }

    /**
     * Returns the requested objects.
     *
     * @return the objects in request order; empty when the request lists none
     */
    public List<Item> objects() {
        return objects;
    }

    /**
     * Reads and parses a body.
     *
     * @param body request body; the caller closes it
     * @param maxBytes maximum number of bytes that may be read
     * @return the parsed request
     * @throws Rejected if the body is invalid (400: not UTF-8, malformed JSON, trailing data, missing {@code basic} transfer,
     *     operation other than {@code upload} or {@code download}, bad {@code oid} or {@code size}) or too large (413)
     * @throws IOException if reading the body fails
     */
    public static BatchRequest parse(InputStream body, long maxBytes) throws IOException, Rejected {
        Counting counted = new Counting(body, maxBytes);
        Reader reader = new java.io.BufferedReader(new InputStreamReader(counted,
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)),
                1 << 16);
        try {
            return new Parser(reader).request();
        } catch (CharacterCodingException e) {
            throw new Rejected(400, "the body is not UTF-8");
        } catch (Counting.Over e) {
            throw new Rejected(413, "the body is too large");
        }
    }

    /** Input that counts the bytes read and throws {@link Over} when the limit is exceeded. */
    private static final class Counting extends InputStream {
        static final class Over extends IOException {
            private static final long serialVersionUID = 1L;

            Over() {
                super("limit");
            }
        }

        private final InputStream in;
        private final long max;
        private long total;

        Counting(InputStream in, long max) {
            this.in = in;
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int c = in.read();
            if (c >= 0 && ++total > max) {
                throw new Over();
            }
            return c;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                total += n;
                if (total > max) {
                    throw new Over();
                }
            }
            return n;
        }
    }

    /** Recursive-descent parser; the depth limit keeps the call depth small. */
    private static final class Parser {
        private final Reader in;
        private int peeked = -2;

        Parser(Reader in) {
            this.in = in;
        }

        private static Rejected bad(String m) {
            return new Rejected(400, m);
        }

        private int peek() throws IOException {
            if (peeked == -2) {
                peeked = in.read();
            }
            return peeked;
        }

        private int next() throws IOException {
            int c = peek();
            peeked = -2;
            return c;
        }

        private int skipSpace() throws IOException {
            int c;
            while ((c = peek()) == ' ' || c == '\t' || c == '\n' || c == '\r') {
                next();
            }
            return c;
        }

        private void expect(int ch) throws IOException, Rejected {
            if (skipSpace() != ch) {
                throw bad("malformed JSON");
            }
            next();
        }

        BatchRequest request() throws IOException, Rejected {
            if (skipSpace() != '{') {
                throw bad("the body is not a JSON object");
            }
            next();
            Boolean upload = null;
            List<Item> objects = Collections.emptyList();
            boolean basicOk = true;
            if (skipSpace() == '}') {
                next();
            } else {
                while (true) {
                    String key = string();
                    expect(':');
                    switch (key) {
                        case "operation" -> {
                            skipSpace();
                            String v = peek() == '"' ? string() : null;
                            if (v == null) {
                                value(2);
                                upload = null;
                            } else {
                                upload = v.equals("upload") ? Boolean.TRUE : v.equals("download") ? Boolean.FALSE : null;
                            }
                        }
                        case "transfers" -> basicOk = transfers();
                        case "objects" -> objects = objects();
                        default -> value(2);
                    }
                    int c = skipSpace();
                    next();
                    if (c == '}') {
                        break;
                    }
                    if (c != ',') {
                        throw bad("malformed JSON");
                    }
                }
            }
            if (skipSpace() != -1) {
                throw bad("trailing data");
            }
            if (!basicOk) {
                throw bad("the basic transfer is required");
            }
            if (upload == null) {
                throw bad("operation must be upload or download");
            }
            return new BatchRequest(upload, objects);
        }

        /** Parses {@code transfers}: an array that must contain {@code "basic"}; returns whether it does. */
        private boolean transfers() throws IOException, Rejected {
            if (skipSpace() != '[') {
                throw bad("transfers must be an array");
            }
            next();
            boolean basic = false;
            if (skipSpace() == ']') {
                next();
                return false;
            }
            while (true) {
                if (skipSpace() == '"') {
                    basic |= string().equals("basic");
                } else {
                    value(3);
                }
                int c = skipSpace();
                next();
                if (c == ']') {
                    return basic;
                }
                if (c != ',') {
                    throw bad("malformed JSON");
                }
            }
        }

        private List<Item> objects() throws IOException, Rejected {
            if (skipSpace() != '[') {
                throw bad("objects must be an array");
            }
            next();
            List<Item> out = new ArrayList<>();
            if (skipSpace() == ']') {
                next();
                return out;
            }
            while (true) {
                out.add(item());
                int c = skipSpace();
                next();
                if (c == ']') {
                    return out;
                }
                if (c != ',') {
                    throw bad("malformed JSON");
                }
            }
        }

        private Item item() throws IOException, Rejected {
            if (skipSpace() != '{') {
                throw bad("an object entry must be an object");
            }
            next();
            String oid = null;
            long size = -1;
            boolean haveSize = false;
            if (skipSpace() == '}') {
                next();
            } else {
                while (true) {
                    String key = string();
                    expect(':');
                    switch (key) {
                        case "oid" -> {
                            if (skipSpace() != '"') {
                                throw bad("oid must be a string");
                            }
                            oid = string();
                        }
                        case "size" -> {
                            size = size();
                            haveSize = true;
                        }
                        default -> value(4);
                    }
                    int c = skipSpace();
                    next();
                    if (c == '}') {
                        break;
                    }
                    if (c != ',') {
                        throw bad("malformed JSON");
                    }
                }
            }
            if (oid == null || !LfsPointer.isOid(oid)) {
                throw bad("oid must be 64 lowercase hex digits");
            }
            if (!haveSize) {
                throw bad("size is required");
            }
            return new Item(oid, size);
        }

        /** Parses {@code size}: an integer from 0 to 2^63-1 (fractions, exponents, negative numbers and strings are rejected); JSON {@code -0} is 0. */
        private long size() throws IOException, Rejected {
            int c = skipSpace();
            boolean minus = c == '-';
            if (minus) {
                next();
                c = peek();
            }
            if (c < '0' || c > '9') {
                throw bad("size must be a non-negative integer");
            }
            StringBuilder sb = new StringBuilder();
            while ((c = peek()) >= '0' && c <= '9') {
                sb.append((char) next());
                if (sb.length() > 19) {
                    throw bad("size is out of range");
                }
            }
            if (c == '.' || c == 'e' || c == 'E') {
                throw bad("size must be an integer");
            }
            if (sb.length() > 1 && sb.charAt(0) == '0') {
                throw bad("malformed number");
            }
            if (minus && !sb.toString().equals("0")) {
                throw bad("size must be a non-negative integer");
            }
            try {
                return Long.parseLong(sb.toString());
            } catch (NumberFormatException e) {
                throw bad("size is out of range");
            }
        }

        /** Parses one string; at most 1024 characters are kept, and a longer string is returned as a marker that matches nothing. */
        private String string() throws IOException, Rejected {
            if (skipSpace() != '"') {
                throw bad("malformed JSON");
            }
            next();
            StringBuilder sb = new StringBuilder();
            boolean over = false;
            while (true) {
                int c = next();
                if (c < 0 || c < 0x20) {
                    throw bad("malformed string");
                }
                if (c == '"') {
                    break;
                }
                if (c == '\\') {
                    int e = next();
                    switch (e) {
                        case '"', '\\', '/' -> c = e;
                        case 'b' -> c = '\b';
                        case 'f' -> c = '\f';
                        case 'n' -> c = '\n';
                        case 'r' -> c = '\r';
                        case 't' -> c = '\t';
                        case 'u' -> {
                            int v = 0;
                            for (int i = 0; i < 4; i++) {
                                int h = Character.digit(next(), 16);
                                if (h < 0) {
                                    throw bad("malformed escape");
                                }
                                v = v * 16 + h;
                            }
                            c = v;
                        }
                        default -> throw bad("malformed escape");
                    }
                }
                if (sb.length() < 1024) {
                    sb.append((char) c);
                } else {
                    over = true;
                }
            }
            return over ? "\0too-long" : sb.toString();
        }

        /** Validates and discards one value; {@code depth} is the nesting depth at which the value sits. */
        private void value(int depth) throws IOException, Rejected {
            if (depth > MAX_DEPTH) {
                throw bad("the nesting is too deep");
            }
            int c = skipSpace();
            switch (c) {
                case '{' -> {
                    next();
                    if (skipSpace() == '}') {
                        next();
                        return;
                    }
                    while (true) {
                        string();
                        expect(':');
                        value(depth + 1);
                        int d = skipSpace();
                        next();
                        if (d == '}') {
                            return;
                        }
                        if (d != ',') {
                            throw bad("malformed JSON");
                        }
                    }
                }
                case '[' -> {
                    next();
                    if (skipSpace() == ']') {
                        next();
                        return;
                    }
                    while (true) {
                        value(depth + 1);
                        int d = skipSpace();
                        next();
                        if (d == ']') {
                            return;
                        }
                        if (d != ',') {
                            throw bad("malformed JSON");
                        }
                    }
                }
                case '"' -> string();
                case 't' -> literal("true");
                case 'f' -> literal("false");
                case 'n' -> literal("null");
                default -> number();
            }
        }

        private void literal(String word) throws IOException, Rejected {
            for (int i = 0; i < word.length(); i++) {
                if (next() != word.charAt(i)) {
                    throw bad("malformed JSON");
                }
            }
        }

        private void number() throws IOException, Rejected {
            int c = peek();
            if (c == '-') {
                next();
                c = peek();
            }
            if (c == '0') {
                next();
            } else if (c >= '1' && c <= '9') {
                while ((c = peek()) >= '0' && c <= '9') {
                    next();
                }
            } else {
                throw bad("malformed JSON");
            }
            if (peek() == '.') {
                next();
                digits();
            }
            if (peek() == 'e' || peek() == 'E') {
                next();
                if (peek() == '+' || peek() == '-') {
                    next();
                }
                digits();
            }
        }

        private void digits() throws IOException, Rejected {
            int c = peek();
            if (c < '0' || c > '9') {
                throw bad("malformed JSON");
            }
            while ((c = peek()) >= '0' && c <= '9') {
                next();
            }
        }
    }
}
