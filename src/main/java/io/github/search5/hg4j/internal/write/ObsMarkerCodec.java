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
package io.github.search5.hg4j.internal.write;

import io.github.search5.hg4j.internal.query.ObsMarker;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Writes one {@link ObsMarker} in the record form of obsstore format version 0 or 1.
 *
 * <p>Converting between versions keeps the value of the marker: a version 0 time zone is in seconds and is rounded
 * down to whole minutes for version 1; a marker that the target version cannot express is refused instead of being stored as a
 * different marker.
 */
public final class ObsMarkerCodec {
    private ObsMarkerCodec() {}

    /**
     * Encodes a marker as a version 1 record.
     *
     * @param m the marker
     * @return the record bytes
     * @throws ObsMarkerRefusedException if a key or value is longer than 255 bytes, there are more than 255 metadata entries or
     *     successors, or a node does not have the width the flags say
     */
    public static byte[] encodeV1(ObsMarker m) throws ObsMarkerRefusedException {
        int w = (m.flags() & 2) != 0 ? 32 : 20;
        int ns = m.successors().size();
        if (ns > 255) {
            throw new ObsMarkerRefusedException("obsolete marker has more than 255 successors");
        }
        if (m.metadata().size() > 255) {
            throw new ObsMarkerRefusedException("obsolete marker has more than 255 metadata entries");
        }
        if (m.flags() < 0 || m.flags() > 0xffff) {
            throw new ObsMarkerRefusedException("obsolete marker flags out of range");
        }
        checkWidth(m.precursor(), w);
        for (byte[] s : m.successors()) {
            checkWidth(s, w);
        }
        int np = m.parents() == null ? 3 : m.parents().size();
        if (m.parents() != null && np > 2) {
            throw new ObsMarkerRefusedException("obsolete marker has more than two parents");
        }
        if (m.parents() != null) {
            for (byte[] p : m.parents()) {
                checkWidth(p, w);
            }
        }
        long meta = 0;
        for (byte[][] kv : m.metadata()) {
            if (kv[0].length > 255 || kv[1].length > 255) {
                throw new ObsMarkerRefusedException("obsolete marker metadata key or value is longer than 255 bytes");
            }
            meta += kv[0].length + kv[1].length;
        }
        long tz = Math.floorDiv(m.tzSeconds(), 60);
        if (tz < Short.MIN_VALUE || tz > Short.MAX_VALUE) {
            throw new ObsMarkerRefusedException("obsolete marker time zone out of range");
        }
        int nparents = m.parents() == null ? 0 : m.parents().size();
        long size = 4 + 8 + 2 + 2 + 3 + (long) w * (1 + ns + nparents) + 2L * m.metadata().size() + meta;
        if (size > Integer.MAX_VALUE) {
            throw new ObsMarkerRefusedException("obsolete marker is too large");
        }
        ByteBuffer b = ByteBuffer.allocate((int) size);
        b.putInt((int) size).putDouble(m.time()).putShort((short) tz).putShort((short) m.flags());
        b.put((byte) ns).put((byte) np).put((byte) m.metadata().size());
        b.put(m.precursor());
        for (byte[] s : m.successors()) {
            b.put(s);
        }
        if (m.parents() != null) {
            for (byte[] p : m.parents()) {
                b.put(p);
            }
        }
        for (byte[][] kv : m.metadata()) {
            b.put((byte) kv[0].length).put((byte) kv[1].length);
        }
        for (byte[][] kv : m.metadata()) {
            b.put(kv[0]).put(kv[1]);
        }
        return b.array();
    }

    /**
     * Encodes a marker as a version 0 record.
     *
     * @param m the marker
     * @return the record bytes
     * @throws ObsMarkerRefusedException if version 0 cannot express the marker: flags above 255 or with the 32-byte node bit, a
     *     metadata key that is {@code date}, {@code p0}, {@code p1}, {@code p2} or contains {@code :} or NUL, a metadata value
     *     with NUL, more than 255 successors, or more than two parents
     */
    public static byte[] encodeV0(ObsMarker m) throws ObsMarkerRefusedException {
        if (!expressibleV0(m)) {
            throw new ObsMarkerRefusedException("obsolete marker cannot be written in obsstore format version 0");
        }
        ByteArrayOutputStream meta = new ByteArrayOutputStream();
        meta.writeBytes(metaBytes(m, true));
        ByteBuffer b = ByteBuffer.allocate(1 + 4 + 1 + 20 * (1 + m.successors().size()) + meta.size());
        b.put((byte) m.successors().size()).putInt(meta.size()).put((byte) m.flags());
        b.put(m.precursor());
        for (byte[] s : m.successors()) {
            b.put(s);
        }
        b.put(meta.toByteArray());
        return b.array();
    }

    /**
     * The metadata of the version 0 form: the marker's own entries, the parent entries and (when asked) the date, sorted by key,
     * written {@code key:value} and joined by NUL.
     *
     * @param m the marker; it must be expressible in version 0
     * @param withDate whether the {@code date} entry is included
     * @return the bytes
     */
    public static byte[] metaBytes(ObsMarker m, boolean withDate) {
        List<byte[][]> entries = new ArrayList<>();
        // a version 0 marker read with a "p0" key already carries it in its metadata
        boolean p0InMeta = false;
        for (byte[][] kv : m.metadata()) {
            if (Arrays.equals(kv[0], new byte[] {'p', '0'})) {
                p0InMeta = true;
            }
            entries.add(kv);
        }
        if (withDate) {
            byte[] time = (timeText(m.time()) + " " + m.tzSeconds()).getBytes(StandardCharsets.ISO_8859_1);
            entries.add(new byte[][] {"date".getBytes(StandardCharsets.ISO_8859_1), time});
        }
        if (m.parents() != null) {
            if (m.parents().isEmpty()) {
                if (!p0InMeta) {
                    entries.add(new byte[][] {{'p', '0'}, new byte[0]});
                }
            } else {
                for (int i = 0; i < m.parents().size(); i++) {
                    entries.add(new byte[][] {("p" + (i + 1)).getBytes(StandardCharsets.ISO_8859_1),
                        HexFormat.of().formatHex(m.parents().get(i)).getBytes(StandardCharsets.ISO_8859_1)});
                }
            }
        }
        entries.sort(Comparator.comparing((byte[][] kv) -> kv[0], Arrays::compareUnsigned));
        ByteArrayOutputStream meta = new ByteArrayOutputStream();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                meta.write(0);
            }
            meta.writeBytes(entries.get(i)[0]);
            meta.write(':');
            meta.writeBytes(entries.get(i)[1]);
        }
        return meta.toByteArray();
    }

    /**
     * Tells whether version 0 can hold the marker with the same value.
     *
     * @param m the marker
     * @return {@code true} if {@link #encodeV0} accepts it
     */
    public static boolean expressibleV0(ObsMarker m) {
        if (m.flags() < 0 || m.flags() > 255 || (m.flags() & 2) != 0 || m.successors().size() > 255) {
            return false;
        }
        if (m.precursor().length != 20 || m.successors().stream().anyMatch(s -> s.length != 20)) {
            return false;
        }
        if (m.parents() != null && (m.parents().size() > 2 || m.parents().stream().anyMatch(p -> p.length != 20))) {
            return false;
        }
        boolean emptyParents = m.parents() != null && m.parents().isEmpty();
        for (byte[][] kv : m.metadata()) {
            String k = new String(kv[0], StandardCharsets.ISO_8859_1);
            if (k.equals("date") || k.equals("p1") || k.equals("p2") || k.indexOf(':') >= 0 || k.indexOf('\0') >= 0) {
                return false;
            }
            if (k.equals("p0") && !emptyParents) {
                return false;
            }
            for (byte c : kv[1]) {
                if (c == 0) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void checkWidth(byte[] node, int w) throws ObsMarkerRefusedException {
        if (node.length != w) {
            throw new ObsMarkerRefusedException("obsolete marker node has the wrong length");
        }
    }

    /**
     * Text of the time as Python's {@code repr} of a float shows it: the shortest digits that read back the same, plain notation
     * for exponents from -4 to 15 (always with a point), otherwise {@code d.ddde+XX} with at least two exponent digits.
     */
    static String timeText(double t) {
        if (Double.isNaN(t)) {
            return "nan";
        }
        if (Double.isInfinite(t)) {
            return t > 0 ? "inf" : "-inf";
        }
        if (t == 0) {
            return (1 / t < 0) ? "-0.0" : "0.0";
        }
        String sign = t < 0 ? "-" : "";
        BigDecimal bd = new BigDecimal(Double.toString(Math.abs(t))).stripTrailingZeros();
        String digits = bd.unscaledValue().toString();
        int exp10 = digits.length() - 1 - bd.scale();
        if (exp10 < -4 || exp10 >= 16) {
            String mant = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            int ae = Math.abs(exp10);
            return sign + mant + "e" + (exp10 < 0 ? "-" : "+") + (ae < 10 ? "0" : "") + ae;
        }
        String plain = bd.toPlainString();
        return sign + (plain.contains(".") ? plain : plain + ".0");
    }
}
