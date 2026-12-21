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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Writes a zip stream. Members are streamed one by one with a trailing data descriptor, and only the central directory is
 * kept in memory, proportional to the number of members. Zip64 records are used for a member of 4 GiB or more and when the
 * archive has 65535 or more members or its directory lies beyond 4 GiB. Unix mode and symlink type are stored in the upper
 * 16 bits of the external attributes. Times are UTC; anything before 1980-01-01 is written as that date. Not thread-safe;
 * one instance writes one archive.
 *
 * @apiNote The central directory is written only by {@link #finish()}. After an error the caller must not call it, so a
 *     truncated archive is never mistaken for a complete one. A member whose actual content length differs from the declared
 *     size fails with an {@link IOException}.
 * @implNote Member names with any non-ASCII byte get the UTF-8 flag. Compression is raw deflate at the default level, or
 *     stored when requested.
 */
public final class ZipWriter {
    private record Central(byte[] name, boolean utf8, int method, long crc, long csize, long usize, long offset, int dosTime,
            int dosDate, long external, boolean zip64) {}

    private final OutputStream out;
    private final boolean stored;
    private final List<Central> central = new ArrayList<>();
    private long pos;

    /**
     * Creates a writer.
     *
     * @param out destination; it is neither closed nor flushed by this class
     * @param stored whether members are stored without compression (the {@code uzip} type)
     */
    public ZipWriter(OutputStream out, boolean stored) {
        this.out = out;
        this.stored = stored;
    }

    /**
     * Writes one member. The content size must be known beforehand because it decides whether zip64 fields are needed.
     *
     * @param name path bytes inside the archive
     * @param size exact content length in bytes
     * @param unixMode Unix mode bits including the file type, stored in the external attributes
     * @param mtime modification time in seconds since the epoch
     * @param content supplier that streams the content into the given sink
     * @throws IOException if writing fails or the content length differs from {@code size}
     */
    public void entry(byte[] name, long size, long unixMode, long mtime, ContentWriter content) throws IOException {
        long t = Math.max(mtime, 315532800L); // 1980-01-01
        LocalDateTime d = LocalDateTime.ofEpochSecond(t, 0, ZoneOffset.UTC);
        int dosTime = d.getHour() << 11 | d.getMinute() << 5 | d.getSecond() / 2;
        int dosDate = Math.max(0, d.getYear() - 1980) << 9 | d.getMonthValue() << 5 | d.getDayOfMonth();
        boolean utf8 = false;
        for (byte b : name) {
            utf8 |= (b & 0x80) != 0;
        }
        boolean zip64 = size >= 0xFFFFFFFFL;
        int method = stored ? 0 : 8;
        long offset = pos;
        ByteBuffer lh = ByteBuffer.allocate(30 + name.length + (zip64 ? 20 : 0)).order(ByteOrder.LITTLE_ENDIAN);
        lh.putInt(0x04034b50);
        lh.putShort((short) (zip64 ? 45 : 20));
        lh.putShort((short) (0x0008 | (utf8 ? 0x0800 : 0)));
        lh.putShort((short) method);
        lh.putShort((short) dosTime);
        lh.putShort((short) dosDate);
        lh.putInt(0);
        lh.putInt(zip64 ? 0xFFFFFFFF : 0);
        lh.putInt(zip64 ? 0xFFFFFFFF : 0);
        lh.putShort((short) name.length);
        lh.putShort((short) (zip64 ? 20 : 0));
        lh.put(name);
        if (zip64) {
            lh.putShort((short) 1).putShort((short) 16).putLong(0).putLong(0);
        }
        write(lh.array());
        CRC32 crc = new CRC32();
        long[] counts = new long[2];
        Deflater def = stored ? null : new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        byte[] buf = new byte[1 << 16];
        OutputStream sink = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                crc.update(b, off, len);
                counts[0] += len;
                if (def == null) {
                    ZipWriter.this.write(b, off, len);
                    counts[1] += len;
                } else {
                    def.setInput(b, off, len);
                    while (!def.needsInput()) {
                        int n = def.deflate(buf);
                        if (n > 0) {
                            ZipWriter.this.write(buf, 0, n);
                            counts[1] += n;
                        }
                    }
                }
            }
        };
        try {
            content.writeTo(sink);
            if (def != null) {
                def.finish();
                while (!def.finished()) {
                    int n = def.deflate(buf);
                    ZipWriter.this.write(buf, 0, n);
                    counts[1] += n;
                }
            }
        } finally {
            if (def != null) {
                def.end();
            }
        }
        if (counts[0] != size) {
            throw new IOException("a member's content length differs from its recorded length");
        }
        ByteBuffer dd = ByteBuffer.allocate(zip64 ? 24 : 16).order(ByteOrder.LITTLE_ENDIAN);
        dd.putInt(0x08074b50).putInt((int) crc.getValue());
        if (zip64) {
            dd.putLong(counts[1]).putLong(counts[0]);
        } else {
            dd.putInt((int) counts[1]).putInt((int) counts[0]);
        }
        write(dd.array());
        central.add(new Central(name, utf8, method, crc.getValue(), counts[1], counts[0], offset, dosTime, dosDate,
                unixMode << 16, zip64));
    }

    /**
     * Writes the central directory and the end records. Not to be called after an error.
     *
     * @throws IOException if writing fails
     */
    public void finish() throws IOException {
        long start = pos;
        for (Central c : central) {
            boolean z = c.zip64() || c.offset() >= 0xFFFFFFFFL;
            ByteBuffer b = ByteBuffer.allocate(46 + c.name().length + (z ? 28 : 0)).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(0x02014b50);
            b.putShort((short) (3 << 8 | (z ? 45 : 20)));
            b.putShort((short) (z ? 45 : 20));
            b.putShort((short) (0x0008 | (c.utf8() ? 0x0800 : 0)));
            b.putShort((short) c.method());
            b.putShort((short) c.dosTime());
            b.putShort((short) c.dosDate());
            b.putInt((int) c.crc());
            b.putInt(z ? 0xFFFFFFFF : (int) c.csize());
            b.putInt(z ? 0xFFFFFFFF : (int) c.usize());
            b.putShort((short) c.name().length);
            b.putShort((short) (z ? 28 : 0));
            b.putShort((short) 0);
            b.putShort((short) 0);
            b.putShort((short) 0);
            b.putInt((int) c.external());
            b.putInt(z ? 0xFFFFFFFF : (int) c.offset());
            b.put(c.name());
            if (z) {
                b.putShort((short) 1).putShort((short) 24).putLong(c.usize()).putLong(c.csize()).putLong(c.offset());
            }
            write(b.array());
        }
        long size = pos - start;
        boolean big = central.size() >= 0xFFFF || start >= 0xFFFFFFFFL || size >= 0xFFFFFFFFL;
        if (big) {
            long eocd64 = pos;
            ByteBuffer z = ByteBuffer.allocate(56 + 20).order(ByteOrder.LITTLE_ENDIAN);
            z.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45).putInt(0).putInt(0)
                    .putLong(central.size()).putLong(central.size()).putLong(size).putLong(start);
            z.putInt(0x07064b50).putInt(0).putLong(eocd64).putInt(1);
            write(z.array());
        }
        ByteBuffer e = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        e.putInt(0x06054b50).putShort((short) 0).putShort((short) 0);
        e.putShort((short) (big ? 0xFFFF : central.size())).putShort((short) (big ? 0xFFFF : central.size()));
        e.putInt(big ? 0xFFFFFFFF : (int) size).putInt(big ? 0xFFFFFFFF : (int) start).putShort((short) 0);
        write(e.array());
    }

    private void write(byte[] b) throws IOException {
        write(b, 0, b.length);
    }

    private void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
        pos += len;
    }

    /** Content supplier that streams a member's content. */
    @FunctionalInterface
    public interface ContentWriter {
        /**
         * Writes the whole content.
         *
         * @param sink destination; do not close it
         * @throws IOException if producing or writing the content fails
         */
        void writeTo(OutputStream sink) throws IOException;
    }
}
