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
package io.github.search5.hg4j.internal.format;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.common.HgDates;
import io.github.search5.hg4j.internal.common.Whitespace;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Parses and serializes changelog entry text.
 *
 * <p>The layout is, line by line: the 40-character hexadecimal manifest node; the user; {@code <time> <timezone>} with
 * optional {@code " <extra>"}; one line per changed file; an empty line; the description.
 *
 * @apiNote Stateless and thread safe. Text is handled as raw bytes and never decoded to characters, so any encoding of
 *     user and description survives a round trip.
 */
public final class ChangesetCodec {
    private ChangesetCodec() {}

    /**
     * Parses a changelog entry.
     *
     * @param text the raw entry text
     * @return the parsed data, with changed files in text order
     * @throws IOException on parse failure, as {@link RepoFormatException} with {@link HgErrorKind#CORRUPT} when the
     *     manifest node line is not 40 hexadecimal characters, the user or date line is missing, the date line has fewer than
     *     two fields, the time is not an integer or decimal number ({@code nan} and {@code inf} included), or an extra item
     *     has no colon or an unknown escape
     */
    public static ChangesetData parse(byte[] text) throws IOException {
        return parse(text, true);
    }

    /**
     * Parses only the head (manifest, user, date, extra); the changed-file list and the description stay empty.
     *
     * <p>Meant for large scans that look at extra only, such as branch and close markers. The head is validated exactly as
     * in {@link #parse(byte[])}.
     *
     * @param text the raw entry text
     * @return the data with empty {@code files} and {@code description}
     * @throws IOException as for {@link #parse(byte[])}
     */
    public static ChangesetData parseHead(byte[] text) throws IOException {
        return parse(text, false);
    }

    private static ChangesetData parse(byte[] text, boolean full) throws IOException {
        int sep = indexOfBlankLine(text);
        int headEnd = sep < 0 ? text.length : sep;
        byte[] desc = sep < 0 || !full ? new byte[0] : Arrays.copyOfRange(text, sep + 2, text.length);
        int p = 0;
        int nl = indexOf(text, (byte) '\n', p, headEnd);
        if (nl < 0 || nl - p != 40) {
            throw corrupt("changeset has no manifest node");
        }
        String manifest = new String(text, p, 40, StandardCharsets.ISO_8859_1);
        if (!ManifestCodec.isHex(manifest)) {
            throw corrupt("changeset manifest node is not hexadecimal");
        }
        p = nl + 1;
        nl = indexOf(text, (byte) '\n', p, headEnd);
        if (nl < 0) {
            throw corrupt("changeset has no date line");
        }
        byte[] user = Arrays.copyOfRange(text, p, nl);
        p = nl + 1;
        nl = indexOf(text, (byte) '\n', p, headEnd);
        int dateEnd = nl < 0 ? headEnd : nl;
        String date = new String(text, p, dateEnd - p, StandardCharsets.ISO_8859_1);
        p = nl < 0 ? headEnd : nl + 1;
        String[] parts = date.split(" ", 3);
        if (parts.length < 2) {
            throw corrupt("changeset date line is malformed");
        }
        long time = parseTime(parts[0]);
        int tz;
        try {
            tz = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            tz = 0; // a non-integer timezone reads as 0, as in Mercurial 7.2; Mercurial also reads 1_0 as 10 because of Python int(), which is not followed on purpose (only hand-made data can contain it)
        }
        List<ExtraEntry> extra = parts.length == 3 ? parseExtra(parts[2].getBytes(StandardCharsets.ISO_8859_1)) : List.of();
        List<byte[]> files = new ArrayList<>();
        while (full && p < headEnd) {
            nl = indexOf(text, (byte) '\n', p, headEnd);
            int end = nl < 0 ? headEnd : nl;
            files.add(Arrays.copyOfRange(text, p, end));
            p = end + 1;
        }
        return new ChangesetData(manifest, user, time, tz, extra, files, desc);
    }

    /**
     * Parses the time field. Integers are exact; a decimal number (optionally with exponent) is truncated toward zero.
     */
    private static long parseTime(String s) throws RepoFormatException {
        int n = s.length();
        int from = n > 0 && s.charAt(0) == '-' ? 1 : 0;
        if (n - from > 0 && n - from <= 18) {
            // fast path for plain integers: avoids a regex match per revision in large scans
            long v = 0;
            int i = from;
            for (; i < n; i++) {
                int c = s.charAt(i) - '0';
                if (c < 0 || c > 9) {
                    break;
                }
                v = v * 10 + c;
            }
            if (i == n) {
                return from == 1 ? -v : v;
            }
        }
        try {
            if (s.matches("-?[0-9]+")) {
                return Long.parseLong(s);
            }
            if (s.matches("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?")) {
                return (long) Double.parseDouble(s);
            }
        } catch (NumberFormatException e) {
            // fall through to the error below
        }
        throw corrupt("changeset time is not a number");
    }

    private static List<ExtraEntry> parseExtra(byte[] raw) throws RepoFormatException {
        List<ExtraEntry> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= raw.length; i++) {
            if (i == raw.length || raw[i] == 0) {
                byte[] item = Arrays.copyOfRange(raw, start, i);
                start = i + 1;
                int colon = ExtraCodec.findUnescapedColon(item);
                if (item.length == 0) {
                    continue;
                }
                if (colon < 0) {
                    throw corrupt("changeset extra item has no colon");
                }
                if (!ExtraCodec.isWellFormed(item)) {
                    throw corrupt("changeset extra has an unknown escape"); // stricter than Mercurial 7.2, which fails only on incomplete \x and a trailing backslash
                }
                out.add(new ExtraEntry(ExtraCodec.decode(Arrays.copyOfRange(item, 0, colon)),
                        ExtraCodec.decode(Arrays.copyOfRange(item, colon + 1, item.length))));
            }
        }
        return out;
    }

    /**
     * Builds the entry text. The input order does not matter: extra items are sorted by key and changed files by path, both
     * as unsigned bytes. Surrounding whitespace of the user is trimmed, the description is cleaned (see
     * {@link #cleanDescription}), and {@code branch=default} is not written.
     *
     * @param d the data to serialize
     * @return the entry text
     * @throws IOException as {@link RepoFormatException} with {@link HgErrorKind#USER} when the trimmed user contains a
     *     newline, or {@link HgErrorKind#DATE} when time or timezone are outside the storable range
     */
    public static byte[] serialize(ChangesetData d) throws IOException {
        byte[] user = Whitespace.trim(d.user());
        for (byte b : user) {
            if (b == '\n') {
                throw new RepoFormatException(HgErrorKind.USER,
                        "username '" + new String(user, StandardCharsets.UTF_8).replace("\n", "\\n")
                                + "' contains a newline");
            }
        }
        try {
            HgDates.checkStored(d.time(), d.tz());
        } catch (IllegalArgumentException e) {
            throw new RepoFormatException(HgErrorKind.DATE, e.getMessage(), e);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.writeBytes(d.manifest().getBytes(StandardCharsets.ISO_8859_1));
        out.write('\n');
        out.writeBytes(user);
        out.write('\n');
        out.writeBytes((d.time() + " " + d.tz()).getBytes(StandardCharsets.US_ASCII));
        List<ExtraEntry> extra = new ArrayList<>();
        for (ExtraEntry e : d.extra()) {
            if (Arrays.equals(e.key(), "branch".getBytes(StandardCharsets.US_ASCII))
                    && Arrays.equals(e.value(), "default".getBytes(StandardCharsets.US_ASCII))) {
                continue;
            }
            extra.add(e);
        }
        extra.sort(Comparator.comparing(ExtraEntry::key, Arrays::compareUnsigned));
        if (!extra.isEmpty()) {
            out.write(' ');
            for (int i = 0; i < extra.size(); i++) {
                if (i > 0) {
                    out.write(0);
                }
                ExtraEntry e = extra.get(i);
                // escape key and value separately; a key is expected not to contain ':'
                out.writeBytes(ExtraCodec.encode(e.key()));
                out.write(':');
                out.writeBytes(ExtraCodec.encode(e.value()));
            }
        }
        out.write('\n');
        List<byte[]> files = new ArrayList<>(d.files());
        files.sort(Arrays::compareUnsigned);
        for (byte[] f : files) {
            out.writeBytes(f);
            out.write('\n');
        }
        out.write('\n');
        out.writeBytes(cleanDescription(d.description()));
        return out.toByteArray();
    }

    /**
     * Normalizes a description: splits on {@code \n}, {@code \r} and {@code \r\n}, strips trailing whitespace of each line,
     * drops leading and trailing empty lines, and joins with {@code \n}.
     */
    static byte[] cleanDescription(byte[] raw) {
        List<byte[]> lines = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= raw.length; i++) {
            boolean end = i == raw.length;
            if (end || raw[i] == '\n' || raw[i] == '\r') {
                int e = i;
                while (e > start && Whitespace.isSpace(raw[e - 1])) {
                    e--;
                }
                lines.add(Arrays.copyOfRange(raw, start, e));
                if (!end && raw[i] == '\r' && i + 1 < raw.length && raw[i + 1] == '\n') {
                    i++;
                }
                start = i + 1;
            }
        }
        int first = 0;
        int last = lines.size();
        while (first < last && lines.get(first).length == 0) {
            first++;
        }
        while (last > first && lines.get(last - 1).length == 0) {
            last--;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        for (int i = first; i < last; i++) {
            if (i > first) {
                out.write('\n');
            }
            out.writeBytes(lines.get(i));
        }
        return out.toByteArray();
    }

    private static int indexOfBlankLine(byte[] t) {
        for (int i = 0; i + 1 < t.length; i++) {
            if (t[i] == '\n' && t[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(byte[] t, byte b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (t[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private static RepoFormatException corrupt(String m) {
        return new RepoFormatException(HgErrorKind.CORRUPT, m);
    }
}
