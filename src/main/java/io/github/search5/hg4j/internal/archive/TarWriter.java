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
package io.github.search5.hg4j.internal.archive;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Writes a tar stream in ustar format with pax extended headers. A long name, a non-ASCII name, a long or non-ASCII link
 * target, and a member of 8 GiB or more are recorded in a pax header. Member content is streamed and its size must be known
 * before it is written. Not thread-safe; one instance writes one archive.
 *
 * @apiNote The end-of-archive marker is written only by {@link #finish()}. After an error the caller must not call it, so a
 *     truncated archive is never mistaken for a complete one. Nothing is buffered beyond one 512-byte header block, so heap
 *     use does not depend on member sizes.
 * @implNote The plain ustar header that follows a pax header carries a fallback form of the name: cut to 100 bytes, with
 *     non-ASCII bytes replaced by {@code _}, and a size capped at the 11-digit octal maximum. Modification times below 0 are
 *     written as 0. User and group ids are 0 and no user or group names are written.
 */
public final class TarWriter {
    private static final int BLOCK = 512;
    private static final long MAX_OCTAL = 077777777777L; // 8 GiB - 1

    private final OutputStream out;
    private long written;

    /**
     * Creates a writer.
     *
     * @param out destination; it is neither closed nor flushed by this class
     */
    public TarWriter(OutputStream out) {
        this.out = out;
    }

    /**
     * Writes the header of a regular file member. The caller then writes exactly {@code size} bytes to {@link #content()} and
     * calls {@link #endContent(long)}.
     *
     * @param name path bytes inside the archive
     * @param size content length in bytes
     * @param mode Unix permission bits
     * @param mtime modification time in seconds since the epoch
     * @throws IOException if writing fails
     */
    public void fileHeader(byte[] name, long size, int mode, long mtime) throws IOException {
        header(name, size, mode, mtime, '0', null);
    }

    /**
     * Writes a symbolic link member, which has no content.
     *
     * @param name path bytes inside the archive
     * @param target link target bytes
     * @param mtime modification time in seconds since the epoch
     * @throws IOException if writing fails
     */
    public void link(byte[] name, byte[] target, long mtime) throws IOException {
        header(name, 0, 0777, mtime, '2', target);
    }

    private void header(byte[] name, long size, int mode, long mtime, char type, byte[] link) throws IOException {
        boolean pax = name.length > 100 || !ascii(name) || size > MAX_OCTAL || link != null && (link.length > 100 || !ascii(link));
        if (pax) {
            ByteArrayOutputStream rec = new ByteArrayOutputStream();
            if (name.length > 100 || !ascii(name)) {
                record(rec, "path", name);
            }
            if (link != null && (link.length > 100 || !ascii(link))) {
                record(rec, "linkpath", link);
            }
            if (size > MAX_OCTAL) {
                record(rec, "size", Long.toString(size).getBytes(StandardCharsets.US_ASCII));
            }
            byte[] data = rec.toByteArray();
            raw(block("PaxHeader".getBytes(StandardCharsets.US_ASCII), data.length, 0644, 0, 'x', null));
            raw(data);
            pad(data.length);
        }
        raw(block(safe(name), Math.min(size, MAX_OCTAL), mode, mtime, type, link == null ? null : safe(link)));
    }

    private static byte[] safe(byte[] n) {
        byte[] b = Arrays.copyOf(n, Math.min(n.length, 100));
        for (int i = 0; i < b.length; i++) {
            if ((b[i] & 0x80) != 0) {
                b[i] = '_';
            }
        }
        return b;
    }

    private static boolean ascii(byte[] b) {
        for (byte x : b) {
            if ((x & 0x80) != 0 || x == 0) {
                return false;
            }
        }
        return true;
    }

    private static void record(ByteArrayOutputStream out, String key, byte[] value) {
        byte[] k = key.getBytes(StandardCharsets.US_ASCII);
        // A pax record is "<len> <key>=<value>\n", where len counts its own digits too.
        int body = k.length + value.length + 3; // ' ' + '=' + '\n'
        int len = body + Integer.toString(body).length();
        if (Integer.toString(len).length() != Integer.toString(body).length()) {
            len++;
        }
        out.writeBytes(Integer.toString(len).getBytes(StandardCharsets.US_ASCII));
        out.write(' ');
        out.writeBytes(k);
        out.write('=');
        out.writeBytes(value);
        out.write('\n');
    }

    private static byte[] block(byte[] name, long size, int mode, long mtime, char type, byte[] link) {
        byte[] h = new byte[BLOCK];
        System.arraycopy(name, 0, h, 0, Math.min(name.length, 100));
        octal(h, 100, 8, mode);
        octal(h, 108, 8, 0);
        octal(h, 116, 8, 0);
        octal(h, 124, 12, size);
        octal(h, 136, 12, Math.max(0, mtime));
        Arrays.fill(h, 148, 156, (byte) ' ');
        h[156] = (byte) type;
        if (link != null) {
            System.arraycopy(link, 0, h, 157, Math.min(link.length, 100));
        }
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, h, 257, 6);
        h[263] = '0';
        h[264] = '0';
        long sum = 0;
        for (byte b : h) {
            sum += b & 0xff;
        }
        byte[] c = String.format("%06o", sum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(c, 0, h, 148, 6);
        h[154] = 0;
        h[155] = ' ';
        return h;
    }

    private static void octal(byte[] h, int off, int len, long v) {
        byte[] s = String.format("%0" + (len - 1) + "o", v).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(s, Math.max(0, s.length - (len - 1)), h, off, Math.min(s.length, len - 1));
    }

    private void raw(byte[] b) throws IOException {
        out.write(b);
        written += b.length;
    }

    private void pad(long size) throws IOException {
        int p = (int) ((BLOCK - size % BLOCK) % BLOCK);
        if (p > 0) {
            raw(new byte[p]);
        }
    }

    /**
     * Returns the stream for member content; the caller does not close it. After writing, {@link #endContent(long)} must be
     * called to write the padding.
     *
     * @return the underlying output stream
     */
    public OutputStream content() {
        return out;
    }

    /**
     * Ends a member: counts the content bytes and pads to the 512-byte block boundary.
     *
     * @param size number of content bytes that were written
     * @throws IOException if writing fails
     */
    public void endContent(long size) throws IOException {
        written += size;
        pad(size);
    }

    /**
     * Writes the end marker: two zero blocks, then zero padding up to a 10240-byte boundary.
     *
     * @throws IOException if writing fails
     */
    public void finish() throws IOException {
        raw(new byte[BLOCK * 2]);
        int rest = (int) ((10240 - written % 10240) % 10240);
        if (rest > 0) {
            raw(new byte[rest]);
        }
    }
}
