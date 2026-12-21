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
package vectors;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Reads an archive produced by the {@code archive} command into the shape used to compare it with the reference results: one
 * map per entry holding name, kind, mode, size, SHA-1, modification time, link target, the text of the metadata file and, for
 * zip, whether the entry is stored uncompressed. The shape matches that of the reference replayer ({@code arch.py}).
 */
public final class ArchiveReader {
    private ArchiveReader() {}

    private static final String META = ".hg_archival.txt";

    private static Map<String, Object> entry(String name, String kind, long mode, byte[] data, Object mtime, String link) throws Exception {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", name);
        e.put("kind", kind);
        e.put("mode", mode);
        e.put("size", (long) data.length);
        e.put("sha1", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data)));
        e.put("mtime", mtime);
        e.put("link", link);
        if (name.endsWith(META)) {
            e.put("text", new String(data, StandardCharsets.UTF_8));
        }
        return e;
    }

    public static List<Map<String, Object>> read(Path path, String type) throws Exception {
        if (type.equals("files")) {
            return readFiles(path);
        }
        byte[] raw = Files.readAllBytes(path);
        if (type.equals("zip") || type.equals("uzip")) {
            return readZip(raw);
        }
        InputStream in = new ByteArrayInputStream(raw);
        switch (type) {
            case "tgz" -> in = new GZIPInputStream(in);
            case "tbz2" -> in = new org.bouncycastle.apache.bzip2.CBZip2InputStream(in);
            case "txz" -> in = new org.tukaani.xz.XZInputStream(in);
            default -> { }
        }
        return readTar(in.readAllBytes());
    }

    private static List<Map<String, Object>> readFiles(Path root) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (p.equals(root) || Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String rel = root.relativize(p).toString();
                if (Files.isSymbolicLink(p)) {
                    out.add(entry(rel, "link", 0777, new byte[0], 0L, Files.readSymbolicLink(p).toString()));
                } else {
                    int perm = Files.isExecutable(p) ? 0755 : 0644;
                    out.add(entry(rel, "file", perm, Files.readAllBytes(p), Files.getLastModifiedTime(p).toMillis() / 1000, ""));
                }
            }
        }
        out.sort((a, b) -> Arrays.compareUnsigned(((String) a.get("name")).getBytes(StandardCharsets.UTF_8),
                ((String) b.get("name")).getBytes(StandardCharsets.UTF_8)));
        return out;
    }

    private static long octal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len && h[i] != 0 && h[i] != ' '; i++) {
            v = v * 8 + (h[i] - '0');
        }
        return v;
    }

    private static String nul(byte[] h, int off, int len) {
        int e = off;
        while (e < off + len && h[e] != 0) {
            e++;
        }
        return new String(h, off, e - off, StandardCharsets.UTF_8);
    }

    private static List<Map<String, Object>> readTar(byte[] t) throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        int pos = 0;
        Map<String, byte[]> pax = new LinkedHashMap<>();
        while (pos + 512 <= t.length) {
            byte[] h = Arrays.copyOfRange(t, pos, pos + 512);
            boolean zero = true;
            for (byte b : h) {
                zero &= b == 0;
            }
            if (zero) {
                break;
            }
            long size = octal(h, 124, 12);
            char type = (char) h[156];
            byte[] data = Arrays.copyOfRange(t, pos + 512, (int) (pos + 512 + size));
            pos += 512 + (int) ((size + 511) / 512 * 512);
            if (type == 'x') {
                int p = 0;
                while (p < data.length) {
                    int sp = p;
                    while (data[sp] != ' ') {
                        sp++;
                    }
                    int len = Integer.parseInt(new String(data, p, sp - p, StandardCharsets.US_ASCII));
                    int eq = sp + 1;
                    while (data[eq] != '=') {
                        eq++;
                    }
                    pax.put(new String(data, sp + 1, eq - sp - 1, StandardCharsets.US_ASCII), Arrays.copyOfRange(data, eq + 1, p + len - 1));
                    p += len;
                }
                continue;
            }
            String name = pax.containsKey("path") ? new String(pax.get("path"), StandardCharsets.UTF_8) : nul(h, 0, 100);
            String link = pax.containsKey("linkpath") ? new String(pax.get("linkpath"), StandardCharsets.UTF_8) : nul(h, 157, 100);
            pax.clear();
            long mode = octal(h, 100, 8);
            long mtime = octal(h, 136, 12);
            if (type == '2') {
                out.add(entry(name, "link", mode, new byte[0], mtime, link));
            } else if (type == '0' || type == 0) {
                out.add(entry(name, "file", mode, data, mtime, ""));
            } else {
                out.add(entry(name, "other", mode, new byte[0], mtime, ""));
            }
        }
        return out;
    }

    private static List<Map<String, Object>> readZip(byte[] z) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(z).order(ByteOrder.LITTLE_ENDIAN);
        int e = z.length - 22;
        while (b.getInt(e) != 0x06054b50) {
            e--;
        }
        long count = b.getShort(e + 10) & 0xffff;
        long cdOff = b.getInt(e + 16) & 0xffffffffL;
        if (count == 0xffff || cdOff == 0xffffffffL) {
            int z64 = e - 20;
            long eocd64 = b.getLong(z64 + 8);
            count = b.getLong((int) eocd64 + 32);
            cdOff = b.getLong((int) eocd64 + 48);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        int p = (int) cdOff;
        for (long i = 0; i < count; i++) {
            int flags = b.getShort(p + 8) & 0xffff;
            int method = b.getShort(p + 10) & 0xffff;
            int dosTime = b.getShort(p + 12) & 0xffff;
            int dosDate = b.getShort(p + 14) & 0xffff;
            long csize = b.getInt(p + 20) & 0xffffffffL;
            int nlen = b.getShort(p + 28) & 0xffff;
            int xlen = b.getShort(p + 30) & 0xffff;
            int clen = b.getShort(p + 32) & 0xffff;
            long ext = b.getInt(p + 38) & 0xffffffffL;
            long off = b.getInt(p + 42) & 0xffffffffL;
            String name = new String(z, p + 46, nlen, (flags & 0x800) != 0 ? StandardCharsets.UTF_8 : StandardCharsets.UTF_8);
            if (csize == 0xffffffffL || off == 0xffffffffL) {
                int x = p + 46 + nlen;
                long usz = b.getLong(x + 4);
                csize = b.getLong(x + 12);
                off = b.getLong(x + 20);
                if (usz < 0) {
                    throw new IOException();
                }
            }
            int lh = (int) off;
            int dataStart = lh + 30 + (b.getShort(lh + 26) & 0xffff) + (b.getShort(lh + 28) & 0xffff);
            byte[] comp = Arrays.copyOfRange(z, dataStart, (int) (dataStart + csize));
            byte[] data;
            if (method == 8) {
                try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(comp), new Inflater(true))) {
                    data = in.readAllBytes();
                }
            } else {
                data = comp;
            }
            List<Long> date = List.of((long) (1980 + (dosDate >> 9)), (long) (dosDate >> 5 & 15), (long) (dosDate & 31),
                    (long) (dosTime >> 11), (long) (dosTime >> 5 & 63), (long) (dosTime & 31) * 2);
            long mode = ext >> 16;
            Map<String, Object> en;
            if ((mode & 0170000) == 0120000) {
                en = entry(name, "link", mode & 07777, new byte[0], date, new String(data, StandardCharsets.UTF_8));
            } else {
                en = entry(name, "file", mode & 07777, data, date, "");
                en.put("stored", method == 0);
            }
            out.add(en);
            p += 46 + nlen + xlen + clen;
        }
        return out;
    }
}
