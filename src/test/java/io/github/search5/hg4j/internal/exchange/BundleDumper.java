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
package io.github.search5.hg4j.internal.exchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import vectors.Hex;

/** Test helper that produces the "canonical text" of the reference answers (spec 12.2). It uses the product reading layer ({@link BundleReader}). */
final class BundleDumper {
    /** Where the base text of a delta is obtained in apply mode. */
    interface Resolver {
        byte[] base(Segment.Kind kind, byte[] name, byte[] node) throws IOException;
    }

    private final Resolver resolver;
    private final List<List<String>> inner = new ArrayList<>();

    private BundleDumper(Resolver resolver) {
        this.resolver = resolver;
    }

    static List<String> dump(InputStream in) throws IOException {
        return new BundleDumper(null).run(in);
    }

    /** Apply mode: emits only the seg and rev lines (text length, sha1, node check). */
    static List<String> apply(InputStream in, Resolver resolver) throws IOException {
        return new BundleDumper(resolver).run(in);
    }

    private static String hex(byte[] b) {
        return Hex.encode(b);
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> run(InputStream in) throws IOException {
        BundleReader r = BundleReader.open(in, ExchangeLimits.defaults()).raw();
        List<String> out = new ArrayList<>();
        if (r.kind() == BundleReader.Kind.BUNDLE2) {
            if (resolver == null) {
                out.add("container HG20");
                for (StreamParam p : r.streamParams()) {
                    out.add("sparam " + hex(p.name()) + " " + (p.hasValue() ? hex(p.value()) : "-"));
                }
            }
            r.onInterrupt(p -> inner.add(part(p)));
            Part p;
            while ((p = r.nextPart()) != null) {
                out.addAll(part(p));
            }
        } else {
            if (resolver == null) {
                out.add("container HG10" + r.bundle1Compression());
            }
            changegroup(r.bundle1Body(), 1, out);
        }
        return out;
    }

    private List<String> part(Part part) {
        try {
            return partLines(part);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private List<String> partLines(Part part) throws IOException {
        String kind = part.kind();
        List<String> body = new ArrayList<>();
        MessageDigest md = sha1();
        long[] size = {0};
        InputStream tee = new InputStream() {
            private final InputStream src = part.payload();

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int n = src.read(b, off, len);
                if (n > 0) {
                    md.update(b, off, n);
                    size[0] += n;
                }
                return n;
            }
        };
        List<List<String>> savedInner = new ArrayList<>(inner);
        inner.clear();
        if (kind.equals("changegroup")) {
            byte[] v = part.param("version");
            String version = v == null ? "01" : new String(v, StandardCharsets.ISO_8859_1);
            body.add("cg " + version);
            changegroup(tee, ChangegroupReader.parseVersion(version), body);
            if (tee.read() >= 0) {
                body.add("trailing");
            }
        } else if (kind.equals("stream2")) {
            byte[] fc = part.param("filecount");
            streamEntries(tee, Integer.parseInt(new String(fc, StandardCharsets.ISO_8859_1)), body);
            if (tee.read() >= 0) {
                body.add("trailing");
            }
        } else {
            ByteArrayOutputStream keep = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            boolean collect = switch (kind) {
                case "bookmarks", "check:bookmarks", "check:heads", "check:updated-heads", "phase-heads", "check:phases",
                        "hgtagsfnodes", "listkeys", "cache:rev-branch-cache", "replycaps" -> true;
                default -> false;
            };
            while ((n = tee.read(buf, 0, buf.length)) >= 0) {
                if (collect) {
                    keep.write(buf, 0, n);
                }
            }
            if (collect) {
                payloadLines(kind, keep.toByteArray(), body);
            }
        }
        byte[] rest = new byte[1 << 16];
        while (tee.read(rest, 0, rest.length) >= 0) {
            // read to the end
        }
        List<String> head = new ArrayList<>();
        head.add((part.interrupted() ? "interrupt " : "part ") + hex(part.typeBytes()) + " " + part.id() + " "
                + (part.mandatory() ? "M" : "A"));
        for (PartParam p : part.params()) {
            head.add(" param " + (p.mandatory() ? "m" : "a") + " " + hex(p.key()) + " " + hex(p.value()));
        }
        head.add(" payload " + size[0] + " " + Hex.encode(md.digest()));
        for (String l : body) {
            head.add(" " + l);
        }
        for (List<String> in : inner) {
            for (String l : in) {
                head.add(" " + l);
            }
        }
        inner.clear();
        inner.addAll(savedInner);
        if (resolver != null) {
            List<String> only = new ArrayList<>();
            for (String l : body) {
                if (l.startsWith("seg ") || l.startsWith("rev ")) {
                    only.add(l);
                }
            }
            return only;
        }
        return head;
    }

    private void changegroup(InputStream in, int version, List<String> out) throws IOException {
        String[] kindName = {null};
        Segment[] cur = {null};
        java.util.Map<String, byte[]> texts = new java.util.HashMap<>();
        new ChangegroupReader(in, version, ExchangeLimits.defaults()).read(new ChangegroupReader.Visitor() {
            @Override
            public void segment(Segment s) {
                cur[0] = s;
                texts.clear();
                switch (s.kind()) {
                    case CHANGELOG -> out.add("seg changelog");
                    case MANIFEST -> out.add("seg manifest");
                    case FILE -> out.add("seg file " + hex(s.name()));
                }
            }

            @Override
            public void delta(DeltaEntry e) throws IOException {
                if (resolver == null) {
                    MessageDigest md = sha1();
                    byte[] buf = new byte[1 << 16];
                    long len = 0;
                    int n;
                    try (InputStream d = e.data()) {
                        while ((n = d.read(buf)) >= 0) {
                            md.update(buf, 0, n);
                            len += n;
                        }
                    }
                    out.add("rev " + hex(e.node()) + " " + hex(e.p1()) + " " + hex(e.p2()) + " " + hex(e.base()) + " "
                            + hex(e.linknode()) + " " + e.flags() + " " + len + " " + Hex.encode(md.digest()));
                    return;
                }
                byte[] delta = e.data().readAllBytes();
                byte[] base;
                String bk = hex(e.base());
                if (bk.equals("0".repeat(40))) {
                    base = new byte[0];
                } else if (texts.containsKey(bk)) {
                    base = texts.get(bk);
                } else {
                    base = resolver.base(cur[0].kind(), cur[0].name(), e.base());
                }
                byte[] text = io.github.search5.hg4j.internal.common.DeltaCodec.apply(base, delta);
                texts.put(hex(e.node()), text);
                byte[] want = io.github.search5.hg4j.internal.revlog.NodeHash.of(e.p1(), e.p2(), text);
                MessageDigest md = sha1();
                out.add("rev " + hex(e.node()) + " " + e.flags() + " " + text.length + " " + Hex.encode(md.digest(text))
                        + " " + (java.util.Arrays.equals(want, e.node()) ? "ok" : "nomatch"));
            }
        });
    }

    private static void streamEntries(InputStream in, int count, List<String> out) throws IOException {
        for (int i = 0; i < count; i++) {
            int kind = in.read();
            if (kind < 0) {
                throw new BundleException(BundleException.Reason.TRUNCATED, "stream2 entry");
            }
            long nl = uvarint(in);
            long dl = uvarint(in);
            byte[] name = in.readNBytes((int) nl);
            MessageDigest md = sha1();
            byte[] buf = new byte[1 << 16];
            for (long left = dl; left > 0; ) {
                int n = in.read(buf, 0, (int) Math.min(left, buf.length));
                if (n < 0) {
                    throw new BundleException(BundleException.Reason.TRUNCATED, "stream2 data");
                }
                md.update(buf, 0, n);
                left -= n;
            }
            out.add("entry " + (char) kind + " " + hex(name) + " " + dl + " " + Hex.encode(md.digest()));
        }
    }

    private static long uvarint(InputStream in) throws IOException {
        long v = 0;
        int shift = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new BundleException(BundleException.Reason.TRUNCATED, "varint");
            }
            v |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                return v;
            }
            shift += 7;
        }
    }

    private static void payloadLines(String kind, byte[] data, List<String> out) throws IOException {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(data);
        switch (kind) {
            case "bookmarks", "check:bookmarks" -> {
                while (b.hasRemaining()) {
                    byte[] node = new byte[20];
                    b.get(node);
                    int ln = b.getShort() & 0xffff;
                    byte[] name = new byte[ln];
                    b.get(name);
                    out.add("bm " + hex(node) + " " + hex(name));
                }
            }
            case "check:heads", "check:updated-heads" -> {
                while (b.hasRemaining()) {
                    byte[] node = new byte[20];
                    b.get(node);
                    out.add("node " + hex(node));
                }
            }
            case "phase-heads", "check:phases" -> {
                while (b.hasRemaining()) {
                    int ph = b.getInt();
                    byte[] node = new byte[20];
                    b.get(node);
                    out.add("phase " + ph + " " + hex(node));
                }
            }
            case "hgtagsfnodes" -> {
                while (b.remaining() >= 40) {
                    byte[] a = new byte[20];
                    byte[] c = new byte[20];
                    b.get(a);
                    b.get(c);
                    out.add("fnode " + hex(a) + " " + hex(c));
                }
            }
            case "listkeys" -> {
                if (data.length > 0) {
                    int start = 0;
                    for (int i = 0; i <= data.length; i++) {
                        if (i == data.length || data[i] == '\n') {
                            int tab = -1;
                            for (int j = start; j < i; j++) {
                                if (data[j] == '\t') {
                                    tab = j;
                                    break;
                                }
                            }
                            if (tab < 0) {
                                throw new BundleException(BundleException.Reason.FORMAT, "bad listkeys line");
                            }
                            out.add("key " + hex(java.util.Arrays.copyOfRange(data, start, tab)) + " "
                                    + hex(java.util.Arrays.copyOfRange(data, tab + 1, i)));
                            start = i + 1;
                        }
                    }
                }
            }
            case "cache:rev-branch-cache" -> {
                while (b.hasRemaining()) {
                    long ln = b.getInt() & 0xffffffffL;
                    long no = b.getInt() & 0xffffffffL;
                    long nc = b.getInt() & 0xffffffffL;
                    byte[] name = new byte[(int) ln];
                    b.get(name);
                    List<String> o = new ArrayList<>();
                    List<String> c = new ArrayList<>();
                    for (long i = 0; i < no; i++) {
                        byte[] n = new byte[20];
                        b.get(n);
                        o.add(hex(n));
                    }
                    for (long i = 0; i < nc; i++) {
                        byte[] n = new byte[20];
                        b.get(n);
                        c.add(hex(n));
                    }
                    out.add("branch " + hex(name) + " " + (o.isEmpty() ? "-" : String.join(",", o)) + " "
                            + (c.isEmpty() ? "-" : String.join(",", c)));
                }
            }
            case "replycaps" -> {
                if (data.length > 0) {
                    int start = 0;
                    for (int i = 0; i <= data.length; i++) {
                        if (i == data.length || data[i] == '\n') {
                            out.add("cap " + hex(java.util.Arrays.copyOfRange(data, start, i)));
                            start = i + 1;
                        }
                    }
                }
            }
            default -> { }
        }
    }
}
