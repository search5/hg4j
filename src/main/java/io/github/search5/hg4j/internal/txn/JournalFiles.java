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
package io.github.search5.hg4j.internal.txn;

import io.github.search5.hg4j.errors.HgErrorKind;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and appends the two transaction journal files: {@code journal} (the length list) and {@code journal.backupfiles} (the
 * backup list).
 *
 * <p>A {@code journal} line is {@code path NUL length LF}. {@code journal.backupfiles} starts with the line {@code 2} and then
 * has lines of four NUL-separated fields: location, file, backup, and a fourth field that is ignored.
 */
final class JournalFiles {
    private JournalFiles() {}

    /** A file to be cut back to a length: the logical path bytes and the length before the change. */
    record Length(byte[] path, long length) {}

    /** A backup entry: location, file and backup name. An empty file or backup name changes the meaning (see {@code Recovery}). */
    record Backup(String location, byte[] file, byte[] backup) {}

    private static String key(byte[] b) {
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    /**
     * Reads the {@code journal} file into a list of lengths, one per logical path, in first-appearance order.
     *
     * @param file the journal file
     * @return the entries; a trailing line without a newline is dropped as a partial write
     * @throws TxnException of kind {@code CORRUPT} for a line without a NUL separator, an unreadable length, a negative length,
     *     or a length of 2^63 or more
     * @throws IOException if the file cannot be read
     * @apiNote When a path appears on several lines, the <b>last</b> line wins. This matches the behavior observed with
     *     Mercurial 7.2. Mercurial skips a line whose length it cannot parse, leaves that file untruncated, and then deletes the
     *     journal, so the store is left with extra bytes and {@code hg verify} reports damage (observed). That is
     *     a defect and it is not followed: this library rejects the journal and changes nothing, so an operator can repair it.
     * @implNote The length column is parsed with Python integer rules (leading zeros, surrounding blanks, a plus sign, and
     *     underscores between digits) by {@link PyInt#parse} so that journals written by Mercurial are read identically.
     */
    static List<Length> readJournal(Path file) throws IOException {
        byte[] raw = Files.readAllBytes(file);
        Map<String, Length> out = new LinkedHashMap<>();
        int s = 0;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] != '\n') {
                continue;
            }
            int nul = -1;
            for (int j = s; j < i; j++) {
                if (raw[j] == 0) {
                    nul = j;
                    break;
                }
            }
            if (nul < 0) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal has a malformed line");
            }
            byte[] path = java.util.Arrays.copyOfRange(raw, s, nul);
            String num = new String(raw, nul + 1, i - nul - 1, StandardCharsets.ISO_8859_1);
            java.math.BigInteger parsed = PyInt.parse(num);
            if (parsed == null) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal has a malformed length");
            }
            if (parsed.signum() < 0 || parsed.bitLength() > 63) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal has a length out of range");
            }
            out.remove(key(path)); // a repeated path: the later line wins
            out.put(key(path), new Length(path, parsed.longValueExact()));
            s = i + 1;
        }
        return new ArrayList<>(out.values());
    }

    /**
     * Reads {@code journal.backupfiles}.
     *
     * @param file the backup list file
     * @return the entries; empty when the file is missing, empty, or has only an incomplete first line
     * @throws TxnException of kind {@code CORRUPT} when the first line is not {@code 2} (a journal of another version), or a
     *     line does not have four fields or has an unknown location
     * @throws IOException if the file cannot be read
     */
    static List<Backup> readBackups(Path file) throws IOException {
        List<Backup> out = new ArrayList<>();
        if (!Files.exists(file)) {
            return out;
        }
        byte[] raw = Files.readAllBytes(file);
        if (raw.length == 0) {
            return out;
        }
        int first = -1;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == '\n') {
                first = i;
                break;
            }
        }
        if (first < 0) {
            return out; // the first line is incomplete, so nothing was written after it
        }
        if (first != 1 || raw[0] != '2') {
            throw new TxnException(HgErrorKind.CORRUPT, "journal was created by a different version");
        }
        int s = first + 1;
        for (int i = s; i < raw.length; i++) {
            if (raw[i] != '\n') {
                continue;
            }
            List<byte[]> f = new ArrayList<>();
            int a = s;
            for (int j = s; j <= i; j++) {
                if (j == i || raw[j] == 0) {
                    f.add(java.util.Arrays.copyOfRange(raw, a, j));
                    a = j + 1;
                }
            }
            if (f.size() != 4) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal backup list has a malformed line");
            }
            String loc = new String(f.get(0), StandardCharsets.ISO_8859_1);
            if (!loc.isEmpty() && !loc.equals(TxnPaths.PLAIN)) {
                throw new TxnException(HgErrorKind.CORRUPT, "journal backup list has an unknown location");
            }
            out.add(new Backup(loc, f.get(1), f.get(2)));
            s = i + 1;
        }
        return out;
    }

    /**
     * Appends one line, with the fields joined by NUL, in a single write.
     *
     * @param out the stream positioned at the end of {@code file}
     * @param file the file {@code out} writes to
     * @param fields the NUL-separated fields of the line
     * @throws IOException if the write fails; the file is first cut back to the previous line boundary, so a partial line never
     *     stays in the journal
     * @implNote The cut-back uses {@link java.io.RandomAccessFile} because a channel would be closed by an interrupt; a failure
     *     of the cut-back itself is attached as a suppressed exception.
     */
    static void appendLine(java.io.OutputStream out, Path file, byte[]... fields) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                line.write(0);
            }
            line.writeBytes(fields[i]);
        }
        line.write('\n');
        long before = Files.size(file);
        try {
            out.write(line.toByteArray());
            out.flush();
        } catch (IOException e) {
            // RandomAccessFile is not closed by thread interruption
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(file.toFile(), "rw")) {
                if (f.length() > before) {
                    f.setLength(before);
                }
            } catch (IOException t) {
                e.addSuppressed(t);
            }
            throw e;
        }
    }
}
