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
package io.github.search5.hg4j.api;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Test helper (V133b): reads an uncompressed bundle2 stream as a list of parts and writes it back. A fake server uses it to duplicate, reorder, change the parameters of,
 * or change the content of individual parts of a real server's getbundle answer ({@link TamperProxy#transform}).
 */
public final class Bundle2Edit {
    private Bundle2Edit() {}

    /** One part. Parameters are {@code {key, value}} pairs, with mandatory parameters first. */
    public static final class P {
        public String type;
        public int id;
        public List<String[]> mand = new ArrayList<>();
        public List<String[]> adv = new ArrayList<>();
        public byte[] payload;

        public P copy() {
            P p = new P();
            p.type = type;
            p.id = id;
            for (String[] a : mand) {
                p.mand.add(a.clone());
            }
            for (String[] a : adv) {
                p.adv.add(a.clone());
            }
            p.payload = payload.clone();
            return p;
        }

        public String param(String key) {
            for (String[] a : mand) {
                if (a[0].equals(key)) {
                    return a[1];
                }
            }
            for (String[] a : adv) {
                if (a[0].equals(key)) {
                    return a[1];
                }
            }
            return null;
        }

        /** Replaces the value of the parameter with the given name, whether mandatory or advisory. If there is none, adds it as an advisory parameter. */
        public P set(String key, String value) {
            for (String[] a : mand) {
                if (a[0].equals(key)) {
                    a[1] = value;
                    return this;
                }
            }
            for (String[] a : adv) {
                if (a[0].equals(key)) {
                    a[1] = value;
                    return this;
                }
            }
            adv.add(new String[] {key, value});
            return this;
        }

        @Override
        public String toString() {
            return type + "#" + id + (mand.isEmpty() ? "" : " m" + mand.stream().map(a -> a[0] + "=" + a[1]).toList())
                    + (adv.isEmpty() ? "" : " a" + adv.stream().map(a -> a[0] + "=" + a[1]).toList()) + " len=" + payload.length;
        }
    }

    public record Stream(byte[] params, List<P> parts) {}

    public static Stream parse(byte[] b) {
        ByteBuffer in = ByteBuffer.wrap(b);
        byte[] magic = new byte[4];
        in.get(magic);
        if (!new String(magic, StandardCharsets.ISO_8859_1).equals("HG20")) {
            throw new IllegalArgumentException("not bundle2");
        }
        byte[] params = new byte[in.getInt()];
        in.get(params);
        List<P> parts = new ArrayList<>();
        while (true) {
            int hs = in.getInt();
            if (hs == 0) {
                break;
            }
            ByteBuffer h = ByteBuffer.wrap(in.array(), in.position(), hs).slice();
            in.position(in.position() + hs);
            P p = new P();
            byte[] t = new byte[h.get() & 0xff];
            h.get(t);
            p.type = new String(t, StandardCharsets.ISO_8859_1);
            p.id = h.getInt();
            int nm = h.get() & 0xff;
            int na = h.get() & 0xff;
            int[][] sizes = new int[nm + na][2];
            for (int i = 0; i < nm + na; i++) {
                sizes[i][0] = h.get() & 0xff;
                sizes[i][1] = h.get() & 0xff;
            }
            for (int i = 0; i < nm + na; i++) {
                byte[] k = new byte[sizes[i][0]];
                h.get(k);
                byte[] v = new byte[sizes[i][1]];
                h.get(v);
                String[] kv = {new String(k, StandardCharsets.ISO_8859_1), new String(v, StandardCharsets.ISO_8859_1)};
                (i < nm ? p.mand : p.adv).add(kv);
            }
            ByteArrayOutputStream pay = new ByteArrayOutputStream();
            while (true) {
                int n = in.getInt();
                if (n == 0) {
                    break;
                }
                byte[] c = new byte[n];
                in.get(c);
                pay.writeBytes(c);
            }
            p.payload = pay.toByteArray();
            parts.add(p);
        }
        return new Stream(params, parts);
    }

    public static byte[] write(Stream s) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes("HG20".getBytes(StandardCharsets.ISO_8859_1));
        o.writeBytes(ByteBuffer.allocate(4).putInt(s.params().length).array());
        o.writeBytes(s.params());
        for (P p : s.parts()) {
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            byte[] t = p.type.getBytes(StandardCharsets.ISO_8859_1);
            h.write(t.length);
            h.writeBytes(t);
            h.writeBytes(ByteBuffer.allocate(4).putInt(p.id).array());
            h.write(p.mand.size());
            h.write(p.adv.size());
            List<String[]> all = new ArrayList<>(p.mand);
            all.addAll(p.adv);
            for (String[] a : all) {
                h.write(a[0].length());
                h.write(a[1].length());
            }
            for (String[] a : all) {
                h.writeBytes(a[0].getBytes(StandardCharsets.ISO_8859_1));
                h.writeBytes(a[1].getBytes(StandardCharsets.ISO_8859_1));
            }
            o.writeBytes(ByteBuffer.allocate(4).putInt(h.size()).array());
            o.writeBytes(h.toByteArray());
            if (p.payload.length > 0) {
                o.writeBytes(ByteBuffer.allocate(4).putInt(p.payload.length).array());
                o.writeBytes(p.payload);
            }
            o.writeBytes(new byte[4]);
        }
        o.writeBytes(new byte[4]);
        return o.toByteArray();
    }
}
