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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * An LFS pointer text. Immutable; it names the object (oid) and its size, not the content itself.
 *
 * @apiNote Parsing checks the total length first and then scans line by line; error messages never include pointer content.
 *     The written form always starts with the {@code version} line, followed by the other keys in byte order.
 */
public final class LfsPointer {
    /** Value of the {@code version} line; when the line is present it must equal this, and a pointer without it is still read, as in Mercurial. */
    public static final String VERSION = "https://git-lfs.github.com/spec/v1";
    /** Maximum length of a pointer text in bytes; a longer text is an unreadable pointer. */
    public static final int MAX_TEXT_BYTES = 1 << 20;

    private static final String KEY_COPY = "x-hg-copy";
    private static final String KEY_COPY_REV = "x-hg-copyrev";
    private static final String KEY_BINARY = "x-is-binary";

    private final String oid;
    private final long size;
    private final SortedMap<String, byte[]> extra;

    private LfsPointer(String oid, long size, SortedMap<String, byte[]> extra) {
        this.oid = oid;
        this.size = size;
        this.extra = extra;
    }

    /**
     * Parses a pointer text.
     *
     * @param text pointer bytes
     * @return the pointer
     * @throws PointerFormatException if the text is too long, has a malformed line, an unknown version, or a missing or
     *     malformed {@code oid} or {@code size}
     * @implNote Lines may end with {@code \n} or {@code \r\n}; keys use {@code a-z 0-9 . -}. Only the {@code sha256:}
     *     object id is accepted.
     */
    public static LfsPointer parse(byte[] text) throws PointerFormatException {
        if (text.length > MAX_TEXT_BYTES) {
            throw new PointerFormatException("LFS pointer is too long");
        }
        Map<String, byte[]> keys = new TreeMap<>();
        int pos = 0;
        while (pos < text.length) {
            int nl = pos;
            while (nl < text.length && text[nl] != '\n') {
                nl++;
            }
            int end = nl;
            if (end > pos && text[end - 1] == '\r') {
                end--;
            }
            int sp = pos;
            while (sp < end && text[sp] != ' ') {
                sp++;
            }
            if (sp == end || sp == pos || !keyChars(text, pos, sp)) {
                throw new PointerFormatException("LFS pointer has a malformed line");
            }
            keys.put(new String(text, pos, sp - pos, StandardCharsets.US_ASCII), java.util.Arrays.copyOfRange(text, sp + 1, end));
            pos = nl + 1;
        }
        byte[] version = keys.remove("version");
        // Mercurial also reads a pointer without a version line (when present it must have the fixed value); writing always starts with version.
        if (version != null && !new String(version, StandardCharsets.ISO_8859_1).equals(VERSION)) {
            throw new PointerFormatException("LFS pointer has an unrecognized version");
        }
        byte[] oidValue = keys.remove("oid");
        if (oidValue == null) {
            throw new PointerFormatException("LFS pointer has no oid");
        }
        String oidText = new String(oidValue, StandardCharsets.ISO_8859_1);
        if (!oidText.startsWith("sha256:") || !isOid(oidText.substring(7))) {
            throw new PointerFormatException("LFS pointer has a malformed oid");
        }
        byte[] sizeValue = keys.remove("size");
        if (sizeValue == null) {
            throw new PointerFormatException("LFS pointer has no size");
        }
        return new LfsPointer(oidText.substring(7), parseSize(sizeValue), unmodifiable(keys));
    }

    /**
     * Creates a pointer.
     *
     * @param oid object id as 64 lower-case hex digits
     * @param size object size in bytes, not negative
     * @param extra additional keys (not {@code version}, {@code oid}, {@code size}) with their values; a key uses
     *     {@code a-z 0-9 . -}, and a value contains no newline and does not end with a carriage return
     * @return the pointer; the values are copied
     * @throws IllegalArgumentException if an argument violates the rules above
     */
    public static LfsPointer of(String oid, long size, SortedMap<String, byte[]> extra) {
        if (!isOid(oid)) {
            throw new IllegalArgumentException("LFS oid must be 64 lowercase hex digits");
        }
        if (size < 0) {
            throw new IllegalArgumentException("LFS size must not be negative");
        }
        Map<String, byte[]> copy = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : extra.entrySet()) {
            String k = e.getKey();
            byte[] v = e.getValue();
            byte[] kb = k.getBytes(StandardCharsets.ISO_8859_1);
            if (k.isEmpty() || !keyChars(kb, 0, kb.length) || k.equals("version") || k.equals("oid") || k.equals("size")) {
                throw new IllegalArgumentException("unusable LFS pointer key");
            }
            for (byte c : v) {
                if (c == '\n') {
                    throw new IllegalArgumentException("LFS pointer value must not contain a newline");
                }
            }
            if (v.length > 0 && v[v.length - 1] == '\r') {
                throw new IllegalArgumentException("LFS pointer value must not end with a carriage return");
            }
            copy.put(k, v.clone());
        }
        return new LfsPointer(oid, size, unmodifiable(copy));
    }

    /**
     * Builds the pointer for a new file revision.
     *
     * @param oid object id as 64 lower-case hex digits
     * @param size content size in bytes
     * @param containsNul whether the content has a NUL byte; if not, {@code x-is-binary 0} is added
     * @param copyPath source path of a copy or rename, or {@code null}
     * @param copyRev source filelog node of the copy, or {@code null}; {@code x-hg-copy} and {@code x-hg-copyrev} are added
     *     only when both are given
     * @return the pointer
     */
    public static LfsPointer forContent(String oid, long size, boolean containsNul, byte @Nullable [] copyPath,
            @Nullable String copyRev) {
        TreeMap<String, byte[]> extra = new TreeMap<>();
        if (!containsNul) {
            extra.put(KEY_BINARY, new byte[] {'0'});
        }
        if (copyPath != null && copyRev != null) {
            extra.put(KEY_COPY, copyPath);
            extra.put(KEY_COPY_REV, copyRev.getBytes(StandardCharsets.ISO_8859_1));
        }
        return of(oid, size, extra);
    }

    /**
     * Returns the object id.
     *
     * @return 64 lower-case hex digits
     */
    public String oid() {
        return oid;
    }

    /**
     * Returns the object size.
     *
     * @return size in bytes
     */
    public long size() {
        return size;
    }

    /**
     * Returns the keys other than {@code version}, {@code oid} and {@code size}.
     *
     * @return unmodifiable map in key byte order
     */
    public SortedMap<String, byte[]> extra() {
        return extra;
    }

    /**
     * Returns the written form: {@code version} first, the rest in key byte order, each line ended by {@code \n}.
     *
     * @return pointer text bytes
     */
    public byte[] toBytes() {
        TreeMap<String, byte[]> all = new TreeMap<>(extra);
        all.put("oid", ("sha256:" + oid).getBytes(StandardCharsets.US_ASCII));
        all.put("size", Long.toString(size).getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLine(out, "version", VERSION.getBytes(StandardCharsets.US_ASCII));
        all.forEach((k, v) -> writeLine(out, k, v));
        return out.toByteArray();
    }

    /**
     * Tells whether the content is binary: only an {@code x-is-binary 0} entry marks it as text; without the key it counts as
     * binary.
     *
     * @return {@code true} if the content is treated as binary
     */
    public boolean isBinary() {
        byte[] v = extra.get(KEY_BINARY);
        return v == null || v.length != 1 || v[0] != '0';
    }

    /**
     * Returns the copy source path.
     *
     * @return a copy of the path bytes, or {@code null} if there is no copy information
     */
    public byte @Nullable [] copyPath() {
        byte[] v = extra.get(KEY_COPY);
        return v == null ? null : v.clone();
    }

    /**
     * Returns the copy source filelog node.
     *
     * @return the node text, or {@code null} if there is no copy information
     */
    public @Nullable String copyRev() {
        byte[] v = extra.get(KEY_COPY_REV);
        return v == null ? null : new String(v, StandardCharsets.ISO_8859_1);
    }

    /**
     * Checks the oid form (64 lower-case hex digits); also used to validate a name before it goes into a path or URL.
     *
     * @param s text to check
     * @return {@code true} if the text is a well-formed oid
     */
    public static boolean isOid(String s) {
        if (s.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return false;
            }
        }
        return true;
    }

    private static boolean keyChars(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            byte c = b[i];
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    private static long parseSize(byte[] digits) throws PointerFormatException {
        if (digits.length == 0 || digits.length > 19) {
            throw new PointerFormatException("LFS pointer has a malformed size");
        }
        long n = 0;
        for (byte c : digits) {
            if (c < '0' || c > '9') {
                throw new PointerFormatException("LFS pointer has a malformed size");
            }
            int d = c - '0';
            if (n > (Long.MAX_VALUE - d) / 10) {
                throw new PointerFormatException("LFS pointer size is out of range");
            }
            n = n * 10 + d;
        }
        return n;
    }

    private static void writeLine(ByteArrayOutputStream out, String key, byte[] value) {
        byte[] k = key.getBytes(StandardCharsets.US_ASCII);
        out.write(k, 0, k.length);
        out.write(' ');
        out.write(value, 0, value.length);
        out.write('\n');
    }

    private static SortedMap<String, byte[]> unmodifiable(Map<String, byte[]> m) {
        return Collections.unmodifiableSortedMap(new TreeMap<>(m));
    }
}
