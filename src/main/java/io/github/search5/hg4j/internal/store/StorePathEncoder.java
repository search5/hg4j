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
package io.github.search5.hg4j.internal.store;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Maps repository paths to store file names.
 *
 * <p>The input is a repository path (bytes, {@code /} separated) and an extension ({@code .i} or {@code .d}). The
 * <em>suffix name</em> (the line written to {@code fncache}) is built first; then, depending on the {@link StoreLayout},
 * byte substitution, per-component rules and a hashed fallback name are applied. The class is stateless and thread safe.
 *
 * @implNote Encoding by layout: {@code FLAT} keeps the suffix name; {@code STORE_PLAIN} only substitutes bytes
 *     (uppercase letters become {@code _} plus lowercase, {@code _} becomes {@code __}, and control bytes, bytes from
 *     {@code 0x7e} up, and {@code " * : < > ? \ |} become {@code ~xx} in lowercase hex); the {@code fncache} layouts
 *     also escape the third byte of reserved Windows device names ({@code aux con prn nul com1-9 lpt1-9}), a trailing
 *     {@code .} or space of a directory component and, with {@code dotencode}, a leading {@code .} or space of a
 *     component. A result longer than 120 bytes is replaced by {@code dh/} plus up to 8 bytes of each leading directory
 *     (lowercased, at most 68 bytes joined), the beginning of the last component, the 40-character SHA-1 of the
 *     suffix name and the extension.
 */
public final class StorePathEncoder {
    private static final int MAX_PATH = 120;
    private static final int MAX_DIR_JOIN = 68;
    private static final int DIR_PIECE = 8;
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final String[] RESERVED = {"aux", "con", "prn", "nul"};

    private StorePathEncoder() {}

    /**
     * Returns the store-relative name of a filelog index ({@code data/...i}) for a {@code fncache} layout.
     *
     * @param repoPath the repository path of the tracked file
     * @param dotencode whether the repository has the {@code dotencode} requirement
     * @return the encoded store-relative index name
     */
    public static byte[] filelogIndexPath(byte[] repoPath, boolean dotencode) {
        return encode(repoPath, ".i", dotencode ? StoreLayout.FNCACHE_DOTENCODE : StoreLayout.FNCACHE);
    }

    /**
     * Returns the store-relative name for a path and extension, with the {@code data/} prefix.
     *
     * @param repoPath the repository path of the tracked file
     * @param ext the extension, {@code .i} or {@code .d}
     * @param layout the store layout that decides the encoding
     * @return the encoded store-relative name
     */
    public static byte[] encode(byte[] repoPath, String ext, StoreLayout layout) {
        return encodeSuffixName(fncacheLine(repoPath, ext), layout);
    }

    /**
     * Returns the {@code fncache} line for a path: {@code data/}, the path and the extension, with the directory suffix
     * rule applied. No byte substitution and no line terminator.
     *
     * @param repoPath the repository path of the tracked file
     * @param ext the extension, {@code .i} or {@code .d}
     * @return the unencoded suffix name
     * @implNote The directory suffix rule appends {@code .hg} to a directory component that ends in {@code .i},
     *     {@code .d} or {@code .hg}, so that no directory can collide with a revlog file name.
     */
    public static byte[] fncacheLine(byte[] repoPath, String ext) {
        return suffixName("data/", repoPath, ext);
    }

    /**
     * Returns the {@code fncache} line of a directory manifest, {@code meta/<dir>/00manifest<ext>}.
     *
     * @param dir the repository path of the directory, without a trailing {@code /}
     * @param ext the extension, {@code .i} or {@code .d}
     * @return the unencoded suffix name
     */
    public static byte[] dirManifestLine(byte[] dir, String ext) {
        byte[] tail = "/00manifest".getBytes(StandardCharsets.US_ASCII);
        byte[] name = Arrays.copyOf(dir, dir.length + tail.length);
        System.arraycopy(tail, 0, name, dir.length, tail.length);
        return suffixName("meta/", name, ext);
    }

    private static byte[] suffixName(String prefix, byte[] path, String ext) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(path.length + 16);
        out.writeBytes(prefix.getBytes(StandardCharsets.US_ASCII));
        int start = 0;
        for (int i = 0; i < path.length; i++) {
            if (path[i] == '/') {
                out.write(path, start, i - start);
                if (endsWithDirSuffix(path, start, i)) {
                    out.writeBytes(".hg".getBytes(StandardCharsets.US_ASCII));
                }
                out.write('/');
                start = i + 1;
            }
        }
        out.write(path, start, path.length - start);
        out.writeBytes(ext.getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static boolean endsWithDirSuffix(byte[] p, int from, int to) {
        int n = to - from;
        if (n >= 2 && p[to - 2] == '.' && (p[to - 1] == 'i' || p[to - 1] == 'd')) {
            return true;
        }
        return n >= 3 && p[to - 3] == '.' && p[to - 2] == 'h' && p[to - 1] == 'g';
    }

    /**
     * Encodes a suffix name (a line of {@code fncache}) for a layout.
     *
     * @param suffix the unencoded suffix name
     * @param layout the store layout that decides the encoding
     * @return the store-relative name, hashed when the plain encoding exceeds 120 bytes
     */
    public static byte[] encodeSuffixName(byte[] suffix, StoreLayout layout) {
        switch (layout) {
            case FLAT:
                return suffix.clone();
            case STORE_PLAIN:
                return encodePlain(suffix);
            default:
                break;
        }
        boolean dot = layout.dotencode();
        byte[] full = encodeShort(suffix, dot, false);
        return full.length <= MAX_PATH ? full : hashName(suffix, dot);
    }

    private static byte[] encodePlain(byte[] suffix) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(suffix.length + 8);
        for (byte b : suffix) {
            mapByte(out, b & 0xff, false);
        }
        return out.toByteArray();
    }

    /** Substitutes one byte. With {@code lower}, uppercase becomes lowercase without {@code _} and {@code _} stays single. */
    private static void mapByte(ByteArrayOutputStream out, int c, boolean lower) {
        if (c >= 'A' && c <= 'Z') {
            if (!lower) {
                out.write('_');
            }
            out.write(c + 32);
        } else if (c == '_') {
            out.write('_');
            if (!lower) {
                out.write('_');
            }
        } else if (c < 0x20 || c >= 0x7e || c == '"' || c == '*' || c == ':' || c == '<' || c == '>' || c == '?'
                || c == '\\' || c == '|') {
            escape(out, c);
        } else {
            out.write(c);
        }
    }

    private static void escape(ByteArrayOutputStream out, int c) {
        out.write('~');
        out.write(HEX[(c >> 4) & 15]);
        out.write(HEX[c & 15]);
    }

    /** Encodes each component of the suffix name without hashing; the first component ({@code data}, {@code meta}) is copied as is. */
    private static byte[] encodeShort(byte[] suffix, boolean dotencode, boolean lower) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(suffix.length + 16);
        int start = 0;
        while (true) {
            int end = start;
            while (end < suffix.length && suffix[end] != '/') {
                end++;
            }
            boolean isDir = end < suffix.length;
            if (start == 0) {
                out.write(suffix, 0, end);
            } else {
                encodePiece(out, suffix, start, end, dotencode, lower, isDir);
            }
            if (!isDir) {
                return out.toByteArray();
            }
            out.write('/');
            start = end + 1;
        }
    }

    private static void encodePiece(ByteArrayOutputStream out, byte[] s, int from, int to, boolean dotencode,
            boolean lower, boolean isDir) {
        int reserved = reservedThirdByte(s, from, to, lower);
        for (int j = from; j < to; j++) {
            int c = s[j] & 0xff;
            boolean special = (j == from && dotencode && (c == '.' || c == ' '))
                    || j == reserved
                    || (isDir && j == to - 1 && (c == '.' || c == ' '));
            if (special) {
                escape(out, lower && c >= 'A' && c <= 'Z' ? c + 32 : c);
            } else {
                mapByte(out, c, lower);
            }
        }
    }

    /** Returns the index of the third byte when the part before the first {@code .} is a reserved name (case-insensitive with {@code fold}), otherwise -1. */
    private static int reservedThirdByte(byte[] s, int from, int to, boolean fold) {
        int dot = to;
        for (int j = from; j < to; j++) {
            if (s[j] == '.') {
                dot = j;
                break;
            }
        }
        int n = dot - from;
        if (n == 3) {
            for (String r : RESERVED) {
                if (matches(s, from, r, fold)) {
                    return from + 2;
                }
            }
        } else if (n == 4 && s[from + 3] >= '1' && s[from + 3] <= '9'
                && (matches(s, from, "com", fold) || matches(s, from, "lpt", fold))) {
            return from + 2;
        }
        return -1;
    }

    private static boolean matches(byte[] s, int from, String name, boolean fold) {
        for (int k = 0; k < name.length(); k++) {
            int c = s[from + k];
            if (fold && c >= 'A' && c <= 'Z') {
                c += 32;
            }
            if (c != name.charAt(k)) {
                return false;
            }
        }
        return true;
    }

    /** Builds the hashed name: {@code dh/}, the directory part, the start of the last component, 40 hash characters and the extension. */
    private static byte[] hashName(byte[] suffix, boolean dotencode) {
        // drop the first 5 bytes (data/ or meta/); for data-s/ the remaining s/ stays as a component
        byte[] lowered = encodeShort(suffix, dotencode, true);
        byte[] lowerForm = Arrays.copyOfRange(lowered, 5, lowered.length);
        List<byte[]> pieces = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= lowerForm.length; i++) {
            if (i == lowerForm.length || lowerForm[i] == '/') {
                pieces.add(Arrays.copyOfRange(lowerForm, start, i));
                start = i + 1;
            }
        }
        ByteArrayOutputStream dir = new ByteArrayOutputStream();
        int joined = 0;
        for (int k = 0; k < pieces.size() - 1; k++) {
            byte[] p = pieces.get(k);
            int take = Math.min(DIR_PIECE, p.length);
            int added = (joined == 0 ? 0 : joined + 1) + take;
            if (added > MAX_DIR_JOIN) {
                break;
            }
            byte[] cut = Arrays.copyOf(p, take);
            if (take > 0 && (cut[take - 1] == '.' || cut[take - 1] == ' ')) {
                cut[take - 1] = '_';
            }
            if (joined != 0) {
                dir.write('/');
            }
            dir.writeBytes(cut);
            joined = added;
        }
        if (dir.size() > 0) {
            dir.write('/');
        }
        byte[] lastPiece = pieces.get(pieces.size() - 1);
        int extLen = extensionLength(suffix);
        int fill = Math.min(Math.max(0, MAX_PATH - 3 - dir.size() - 40 - extLen), lastPiece.length);
        ByteArrayOutputStream out = new ByteArrayOutputStream(MAX_PATH);
        out.writeBytes("dh/".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(dir.toByteArray());
        out.write(lastPiece, 0, fill);
        out.writeBytes(sha1Hex(suffix));
        out.write(suffix, suffix.length - extLen, extLen);
        return out.toByteArray();
    }

    /** Length of the last component's extension including the {@code .}; a leading dot of the name is not an extension. 0 if none. */
    private static int extensionLength(byte[] suffix) {
        int slash = suffix.length - 1;
        while (slash >= 0 && suffix[slash] != '/') {
            slash--;
        }
        for (int i = suffix.length - 1; i > slash + 1; i--) {
            if (suffix[i] == '.') {
                return suffix.length - i;
            }
        }
        return 0;
    }

    /**
     * Maps an unencoded logical path, as recorded in the transaction journal and backup list, to its store-relative name
     * for this layout.
     *
     * <p>A path that starts with {@code data/}, {@code meta/}, {@code data-s/} or {@code meta-s/} gets the directory
     * suffix rule and the layout's encoding; any other path ({@code 00changelog.i}, {@code phaseroots},
     * {@code journal.backupfiles} and so on) is returned unchanged.
     *
     * @param logical the logical path
     * @param layout the store layout that decides the encoding
     * @return a new array with the store-relative name
     */
    public static byte[] encodeLogical(byte[] logical, StoreLayout layout) {
        for (String prefix : new String[] {"data/", "meta/", "data-s/", "meta-s/"}) {
            byte[] pb = prefix.getBytes(StandardCharsets.US_ASCII);
            if (logical.length > pb.length && Arrays.equals(Arrays.copyOf(logical, pb.length), pb)) {
                byte[] rest = Arrays.copyOfRange(logical, pb.length, logical.length);
                return encodeSuffixName(suffixName(prefix, rest, ""), layout);
            }
        }
        return logical.clone();
    }

    private static byte[] sha1Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(data);
            byte[] h = new byte[40];
            for (int i = 0; i < 20; i++) {
                h[2 * i] = HEX[(d[i] >> 4) & 15];
                h[2 * i + 1] = HEX[d[i] & 15];
            }
            return h;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
