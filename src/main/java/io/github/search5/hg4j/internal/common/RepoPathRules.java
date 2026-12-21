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
package io.github.search5.hg4j.internal.common;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Validity rules for repository paths on write and on file system output.
 *
 * <p>A path is a byte string whose components are separated by {@code /}. Reads are not rejected by these checks; they apply
 * to every write and to every output to a file system.
 *
 * @implNote The checks guard against names that a recipient's file system could turn into {@code .hg} or into a location
 *     outside the repository: absolute and drive-letter forms, NUL, CR and LF, {@code .} and {@code ..} components, and
 *     {@code .hg} spelled with ignorable Unicode characters, different case, an alternate-stream suffix, or trailing dots and
 *     spaces.
 */
public final class RepoPathRules {
    private RepoPathRules() {}

    /**
     * One manifest entry.
     *
     * @param path the path as bytes
     * @param flag {@code ""}, {@code "x"} (executable), or {@code "l"} (symbolic link)
     */
    public record Entry(byte[] path, String flag) {}

    private static final boolean WINDOWS_HOST = System.getProperty("os.name", "").startsWith("Windows");

    /**
     * Tells whether this server's operating system can store the repository path.
     *
     * @param path repository path as bytes
     * @return {@code true} if the path can be stored here
     */
    public static boolean isValidPath(byte[] path) {
        return isValidPath(path, WINDOWS_HOST);
    }

    /**
     * Tells whether the path is valid as an archive member name or prefix; Windows rules apply everywhere because the recipient may use Windows.
     *
     * @param path repository path as bytes
     * @return {@code true} if the path is valid for an archive
     */
    public static boolean isValidArchivePath(byte[] path) {
        return isValidPath(path, true);
    }

    /**
     * Shared implementation of the two checks above.
     *
     * @param windowsDrives if true, any name that starts with one letter and {@code :} is rejected; if false, only when the
     *     colon is followed by {@code /}, {@code \}, or the end
     */
    static boolean isValidPath(byte[] path, boolean windowsDrives) {
        int n = path.length;
        if (n == 0 || path[0] == '/' || path[n - 1] == '/'
                || leavesRepositoryOnWindows(path, windowsDrives)) {
            return false;
        }
        int start = 0;
        for (int i = 0; i <= n; i++) {
            byte b = i < n ? path[i] : (byte) '/';
            if (i < n && (b == 0 || b == '\n' || b == '\r')) {
                return false;
            }
            if (b == '/') {
                if (!isValidComponent(path, start, i)) {
                    return false;
                }
                start = i + 1;
            }
        }
        return true;
    }

    private static final byte[] LARGEFILE_PREFIX = {'.', 'h', 'g', 'l', 'f', '/'};

    /**
     * Tells whether Windows would read the name as root-relative, as UNC (starts with {@code \}), or as a drive (one letter and
     * {@code :}). For the marker files of largefiles the location they take in a working copy (after {@code .hglf/}) is
     * checked too.
     */
    private static boolean leavesRepositoryOnWindows(byte[] path, boolean windowsDrives) {
        if (rooted(path, 0, windowsDrives)) {
            return true;
        }
        int prefix = LARGEFILE_PREFIX.length;
        if (path.length <= prefix) {
            return false;
        }
        for (int i = 0; i < prefix; i++) {
            byte b = path[i];
            if ((b >= 'A' && b <= 'Z' ? b + 32 : b) != LARGEFILE_PREFIX[i]) {
                return false;
            }
        }
        return rooted(path, prefix, windowsDrives);
    }

    private static boolean rooted(byte[] path, int from, boolean windowsDrives) {
        if (path[from] == '\\') {
            return true;
        }
        if (!drive(path, from)) {
            return false;
        }
        int next = from + 2;
        return windowsDrives || path.length == next || path[next] == '/' || path[next] == '\\';
    }

    private static boolean drive(byte[] path, int from) {
        int lower = path[from] | 0x20;
        return lower >= 'a' && lower <= 'z' && path.length > from + 1 && path[from + 1] == ':';
    }

    /** Tells whether the text is {@code ..} followed only by dots and spaces and contains a space; tools that strip trailing spaces turn it into {@code ..}. */
    private static boolean isSpacedDotDot(String s) {
        if (!s.startsWith("..") || s.indexOf(' ') < 0) {
            return false;
        }
        for (int i = 2; i < s.length(); i++) {
            if (s.charAt(i) != '.' && s.charAt(i) != ' ') {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidComponent(byte[] p, int from, int to) {
        int len = to - from;
        if (len == 0) {
            return false;
        }
        if (len == 1 && p[from] == '.') {
            return false;
        }
        if (len == 2 && p[from] == '.' && p[from + 1] == '.') {
            return false;
        }
        return !isDotHgLike(p, from, to);
    }

    /**
     * Tells whether a component could become {@code .hg} on the recipient's file system.
     *
     * <p>Ignorable characters are removed and case is ignored; then each part split at the Windows separator {@code \} is
     * stripped of an alternate stream (after {@code :}) and of trailing dots and spaces. A {@code ..} that appears after
     * splitting at {@code \} is rejected as well.
     */
    private static boolean isDotHgLike(byte[] p, int from, int to) {
        String s = folded(p, from, to);
        if (s.indexOf('\\') < 0) {
            return isSpacedDotDot(s) || isDotHgName(windowsName(s));
        }
        for (String part : s.split("\\\\")) {
            if (part.equals("..") || isSpacedDotDot(part) || isDotHgName(windowsName(part))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDotHgName(String s) {
        return s.equals(".hg") || isNumbered(s, "hg~") || isNumbered(s, "hg8b6c~");
    }

    /** Removes ignorable Unicode characters and lower-cases ASCII letters; each character of the result is one byte. */
    private static String folded(byte[] p, int from, int to) {
        byte[] buf = new byte[to - from];
        int n = 0;
        for (int i = from; i < to; ) {
            int skip = ignorableLength(p, i, to);
            if (skip > 0) {
                i += skip;
                continue;
            }
            byte b = p[i++];
            buf[n++] = b >= 'A' && b <= 'Z' ? (byte) (b + 32) : b;
        }
        return new String(buf, 0, n, StandardCharsets.ISO_8859_1);
    }

    /** The name Windows actually opens: the text before the first {@code :} (NTFS alternate stream) with all trailing dots and spaces removed. */
    private static String windowsName(String s) {
        int n = s.indexOf(':');
        if (n < 0) {
            n = s.length();
        }
        while (n > 0 && (s.charAt(n - 1) == '.' || s.charAt(n - 1) == ' ')) {
            n--;
        }
        return s.substring(0, n);
    }

    /**
     * Tells whether the path is a reserved sub-repository name that web commits and tag commits must refuse in new paths:
     * {@code .hgsub} or {@code .hgsubstate} at the root, or a first component {@code .hglf}.
     *
     * <p>The comparison uses the same normalization as {@link #isValidPath(byte[])}, because clients on file systems that
     * ignore case, strip trailing dots and spaces, or drop ignorable Unicode characters see the same name ({@code .HGSUB},
     * {@code .hgsub.}, {@code ".hgsub "}, and {@code .Hg‌lf/x} all match). {@code d/.hgsub} and other names such as
     * {@code .hglfx} and {@code .hgsubx} do not.
     *
     * @param path repository path as bytes
     * @return {@code true} if the path is a reserved sub-repository name
     */
    public static boolean isSubrepoReserved(byte[] path) {
        int slash = -1;
        for (int i = 0; i < path.length; i++) {
            if (path[i] == '/') {
                slash = i;
                break;
            }
        }
        String first = windowsName(folded(path, 0, slash < 0 ? path.length : slash));
        if (first.equals(".hglf")) {
            return true;
        }
        return slash < 0 && (first.equals(".hgsub") || first.equals(".hgsubstate"));
    }

    private static boolean isNumbered(String s, String prefix) {
        if (!s.startsWith(prefix) || s.length() == prefix.length()) {
            return false;
        }
        for (int i = prefix.length(); i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** Start and end pairs, ascending, of the Unicode Default_Ignorable_Code_Point ranges, including the characters HFS+ ignores. */
    private static final int[] IGNORABLE = {
        0x00AD, 0x00AD, 0x034F, 0x034F, 0x061C, 0x061C, 0x115F, 0x1160, 0x17B4, 0x17B5, 0x180B, 0x180F, 0x200B, 0x200F,
        0x202A, 0x202E, 0x2060, 0x206F, 0x3164, 0x3164, 0xFE00, 0xFE0F, 0xFEFF, 0xFEFF, 0xFFA0, 0xFFA0, 0xFFF0, 0xFFF8,
        0x1BCA0, 0x1BCA3, 0x1D173, 0x1D17A, 0xE0000, 0xE0FFF,
    };

    /** Returns the byte length of the UTF-8 character at {@code i} if it is an ignorable one, otherwise 0; an invalid byte sequence is never ignorable. */
    private static int ignorableLength(byte[] p, int i, int to) {
        int lead = p[i] & 0xff;
        int len = lead >= 0xf0 ? 4 : lead >= 0xe0 ? 3 : lead >= 0xc2 ? 2 : 0;
        if (len == 0 || lead > 0xf4 || i + len > to) {
            return 0;
        }
        int cp = lead & (0x7f >> len);
        for (int k = 1; k < len; k++) {
            int b = p[i + k] & 0xff;
            if ((b & 0xc0) != 0x80) {
                return 0;
            }
            cp = cp << 6 | b & 0x3f;
        }
        if (len == 3 && cp < 0x800 || len == 4 && cp < 0x10000) {
            return 0;
        }
        for (int r = 0; r < IGNORABLE.length; r += 2) {
            if (cp >= IGNORABLE[r] && cp <= IGNORABLE[r + 1]) {
                return len;
            }
        }
        return 0;
    }

    /**
     * Tells whether all paths of one manifest are acceptable: each path must be valid, and no file path may be a parent
     * directory of another (symbolic links included). Two files that differ only in case are allowed.
     *
     * @param entries manifest entries
     * @return {@code true} if every path is acceptable
     */
    public static boolean isValidTree(List<Entry> entries) {
        Set<String> files = new HashSet<>();
        for (Entry e : entries) {
            if (!isValidPath(e.path())) {
                return false;
            }
            files.add(new String(e.path(), StandardCharsets.ISO_8859_1));
        }
        for (String f : files) {
            for (int i = f.indexOf('/'); i >= 0; i = f.indexOf('/', i + 1)) {
                if (files.contains(f.substring(0, i))) {
                    return false;
                }
            }
        }
        return true;
    }
}
