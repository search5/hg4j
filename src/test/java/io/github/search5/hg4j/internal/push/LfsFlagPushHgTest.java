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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.lfs.LfsPointer;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Compares the rejection, when a push receives a changegroup (version 03) containing a file revision with revision flags set, against real hg's {@code unbundle} (both the standard 7.2 build and Rust 7.2.4).
 * Four kinds of receiving repository are used: neither the lfs extension nor the requirement (plain), the extension disabled with {@code lfs = !} (off),
 * the extension enabled only (ext, no objects), and the extension enabled with objects present (objs).
 *
 * <p>hg's {@code unbundle} does not check whether the LFS object exists, but under L-43 this library accepts a new LFS revision only when its object is present (more
 * strict than the original: {@link #STRICTER}). Otherwise, acceptance versus rejection, the repository staying unchanged after a rejection, and the changesets that arrive after acceptance must match hg.
 */
@Tag("serial")
class LfsFlagPushHgTest {
    private static final HexFormat HEX = HexFormat.of();

    /** Model of a changegroup version 03: the changelog section, the manifest section, the tree-manifest sections and the file sections (name, entries). */
    private static final class Cg {
        final List<byte[]> cl = new ArrayList<>();
        final List<byte[]> mf = new ArrayList<>();
        final List<Object[]> trees = new ArrayList<>();
        final List<Object[]> files = new ArrayList<>();

        static Cg parse(byte[] pay) {
            Cg c = new Cg();
            int[] pos = {0};
            group(pay, pos, c.cl);
            group(pay, pos, c.mf);
            sections(pay, pos, c.trees);
            sections(pay, pos, c.files);
            assertThat(pos[0]).as("changegroup 끝").isEqualTo(pay.length);
            return c;
        }

        private static void sections(byte[] pay, int[] pos, List<Object[]> into) {
            while (true) {
                int len = u32(pay, pos[0]);
                pos[0] += 4;
                if (len == 0) {
                    return;
                }
                byte[] name = Arrays.copyOfRange(pay, pos[0], pos[0] + len - 4);
                pos[0] += len - 4;
                List<byte[]> g = new ArrayList<>();
                group(pay, pos, g);
                into.add(new Object[] {name, g});
            }
        }

        private static void group(byte[] pay, int[] pos, List<byte[]> into) {
            while (true) {
                int len = u32(pay, pos[0]);
                pos[0] += 4;
                if (len == 0) {
                    return;
                }
                into.add(Arrays.copyOfRange(pay, pos[0], pos[0] + len - 4));
                pos[0] += len - 4;
            }
        }

        @SuppressWarnings("unchecked")
        static List<byte[]> chunks(Object[] f) {
            return (List<byte[]>) f[1];
        }

        Object[] file(String name) {
            for (Object[] f : files) {
                if (new String((byte[]) f[0], StandardCharsets.ISO_8859_1).equals(name)) {
                    return f;
                }
            }
            throw new IllegalStateException("no file section " + name);
        }

        byte[] write() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            writeGroup(o, cl);
            writeGroup(o, mf);
            writeSections(o, trees);
            writeSections(o, files);
            return o.toByteArray();
        }

        private static void writeSections(ByteArrayOutputStream o, List<Object[]> secs) {
            for (Object[] f : secs) {
                putInt(o, ((byte[]) f[0]).length + 4);
                o.writeBytes((byte[]) f[0]);
                writeGroup(o, chunks(f));
            }
            putInt(o, 0);
        }

        private static void writeGroup(ByteArrayOutputStream o, List<byte[]> g) {
            for (byte[] c : g) {
                putInt(o, c.length + 4);
                o.writeBytes(c);
            }
            putInt(o, 0);
        }
    }

    private static int u32(byte[] b, int p) {
        return ((b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
    }

    private static void putInt(ByteArrayOutputStream o, int v) {
        o.write(v >>> 24);
        o.write(v >>> 16);
        o.write(v >>> 8);
        o.write(v);
    }

    private static byte[] sha1(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            for (byte[] p : parts) {
                md.update(p);
            }
            return md.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An entry made of a 102-byte header (node, p1, p2, base, link, flags) and a full-text delta whose base is null. */
    private static byte[] fullChunk(byte[] node, byte[] link, int flags, byte[] text) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(node);
        o.writeBytes(new byte[20]);
        o.writeBytes(new byte[20]);
        o.writeBytes(new byte[20]);
        o.writeBytes(link);
        o.write(flags >> 8);
        o.write(flags);
        putInt(o, 0);
        putInt(o, 0);
        putInt(o, text.length);
        o.writeBytes(text);
        return o.toByteArray();
    }

    private static void setFlags(byte[] chunk, int flags) {
        chunk[100] = (byte) (flags >> 8);
        chunk[101] = (byte) flags;
    }

    private record Case(String name, Consumer<Cg> mutate, Map<String, byte[]> objects) {}

    private static final String FLAGS = "unsupported revision flags";
    private static final String LFS_OFF = "does not accept lfs revisions";
    private static final String MISSING = "is missing or has a different size";
    private static final String INTEGRITY = "integrity check failed";
    private static final String BAD_POINTER = "invalid lfs pointer";
    private static final String CENSORED = "censored revision without a tombstone";

    /**
     * The message the text must contain when this library rejects (if none is expected, the push must be accepted). Rules per receiving repository: plain stops at the LFS revision in the first file section a,
     * while ext and objs first check each revision on its own (flags, censor marker, pointer shape) and only afterwards the object checks (missing, length, node).
     */
    private static String expected(String name, String kind) {
        if (name.equals("a-lfs-flag-cleared")) {
            return INTEGRITY; // a pointer text whose flags were cleared does not match its node (R-110 1)
        }
        if (kind.equals("plain") || kind.equals("off")) {
            return LFS_OFF;
        }
        boolean objs = kind.equals("objs");
        switch (name) {
            case "b-censored-no-tombstone":
                return CENSORED;
            case "b-lfs-not-a-pointer", "orphan-bad-pointer":
                return BAD_POINTER;
            case "control", "a-copies-flag-only", "b-flag-1000", "orphan-present":
                return objs ? null : MISSING;
            case "orphan-absent", "orphan-wrong-size":
                return MISSING;
            case "orphan-mismatch":
                return objs ? INTEGRITY : MISSING;
            default:
                return FLAGS; // b-flag-<bit>
        }
    }

    /**
     * What hg accepts but this library rejects (stricter than the original; spec S07 R-110 1, 5, S09 L-43, and "other flags are rejected" in S04 7.3):
     * low-bit flags 0x40~0x800 (hg accepts them, and verify stays clean when it reads them), the LFS flag on text that is not a pointer, a revision whose flags were cleared so the node no longer matches,
     * and a new LFS revision whose object is missing or has a different length or node (including orphans).
     */
    private static final java.util.Set<String> STRICTER = new java.util.TreeSet<>();

    static {
        for (String k : new String[] {"ext", "objs"}) {
            for (String b : new String[] {"40", "80", "100", "200", "400", "800"}) {
                STRICTER.add("b-flag-" + b + "|" + k);
            }
            for (String c : new String[] {"b-lfs-not-a-pointer", "orphan-bad-pointer", "orphan-absent", "orphan-mismatch",
                    "orphan-wrong-size"}) {
                STRICTER.add(c + "|" + k);
            }
        }
        for (String k : new String[] {"plain", "off", "ext", "objs"}) {
            STRICTER.add("a-lfs-flag-cleared|" + k);
        }
        for (String c : new String[] {"control", "a-copies-flag-only", "b-flag-1000", "orphan-present"}) {
            STRICTER.add(c + "|ext");
        }
    }

    private static Path newSource(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        Files.writeString(src.resolve(".hg/hgrc"),
                "[extensions]\nlfs=\n[lfs]\nthreshold=10\nusercache=" + dir.resolve("srcuc") + "\n");
        Files.writeString(src.resolve("a"), "hello hello hello big\n");
        Files.writeString(src.resolve("b"), "small\n");
        assertThat(TestHg.run(src, "commit", "-Aqm", "one", "-d", "1 0").rc()).isZero();
        Files.writeString(src.resolve("a"), "second second second\n");
        assertThat(TestHg.run(src, "commit", "-qm", "two", "-d", "2 0").rc()).isZero();
        return src;
    }

    private static byte[] changegroupPayload(Path bundle) throws Exception {
        try (InputStream in = Files.newInputStream(bundle);
                BundleReader r = BundleReader.open(in, ExchangeLimits.defaults())) {
            Part p;
            while ((p = r.nextPart()) != null) {
                if (p.kind().equals("changegroup")) {
                    return p.payload().readAllBytes();
                }
            }
        }
        throw new IllegalStateException("no changegroup part");
    }

    private static byte[] bundleFile(byte[] cg) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bo, Bundle2Writer.Compression.NONE)) {
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03")))) {
                po.write(cg);
            }
            w.finish();
        }
        return bo.toByteArray();
    }

    private static byte[] pushBody(byte[] cg) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
            w.writePart("REPLYCAPS", List.of(), "HG20\nchangegroup=01,02,03".getBytes(StandardCharsets.ISO_8859_1));
            try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03")))) {
                po.write(cg);
            }
            w.finish();
        }
        return out.toByteArray();
    }

    /** Creates one receiving repository; kind is plain, off, ext or objs. */
    private static Path newDest(Path dir, String name, String kind, Path src, Map<String, byte[]> extraObjects) throws Exception {
        Path d = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", d.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
        if (kind.equals("off")) {
            // S09 L-41: a repository with the extension disabled by `lfs = !` rejects a 0x2000 revision just like one with neither requirement nor extension
            Files.writeString(d.resolve(".hg/hgrc"), "[extensions]\nlfs = !\n");
        } else if (!kind.equals("plain")) {
            Files.writeString(d.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nusercache=" + dir.resolve("destuc") + "\n");
        }
        if (kind.equals("objs")) {
            Path from = src.resolve(".hg/store/lfs/objects");
            Path to = d.resolve(".hg/store/lfs/objects");
            try (var s = Files.walk(from)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    Path t = to.resolve(from.relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(t);
                    } else {
                        Files.copy(p, t);
                    }
                }
            }
            for (var e : extraObjects.entrySet()) {
                Path t = to.resolve(e.getKey().substring(0, 2)).resolve(e.getKey().substring(2));
                Files.createDirectories(t.getParent());
                Files.write(t, e.getValue());
            }
        }
        return d;
    }

    private static String nodes(Path dir, String hg, Path repo) throws Exception {
        return TestHg.runWith(hg, dir, "-R", repo.toString(), "log", "--hidden", "-T", "{node}\n").out().trim();
    }

    private static String printable(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) {
            s.append(x >= 32 && x < 127 ? (char) x : ' ');
        }
        return s.toString().replaceAll(" {2,}", " ").trim();
    }

    @Test
    void flaggedFileRevisionsAreAcceptedAndRejectedLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("lfsflag-");
        try {
            Path src = newSource(dir);
            Path base = dir.resolve("base.hg");
            assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", "none-v2", "--config",
                    "lfs.url=null://", base.toString()).rc()).isZero();
            byte[] cgBase = changegroupPayload(base);
            assertThat(Cg.parse(cgBase).write()).as("changegroup 03 왕복").isEqualTo(cgBase);
            byte[] tipNode = HEX.parseHex(TestHg.run(src, "-R", src.toString(), "log", "-r", "tip", "-T", "{node}").out().trim());

            byte[] objX = "orphan object content\n".getBytes(StandardCharsets.UTF_8);
            byte[] objY = "orphan OBJECT content\n".getBytes(StandardCharsets.UTF_8);
            LfsPointer ptrX = LfsPointer.of(sha256(objX), objX.length, new TreeMap<>());
            List<Case> cases = new ArrayList<>();
            cases.add(new Case("control", c -> { }, Map.of()));
            // an unknown flag bit and a censor marker (on one revision of file b)
            for (int bit : new int[] {0x0001, 0x0002, 0x0004, 0x0008, 0x0010, 0x0020, 0x0040, 0x0080, 0x0100, 0x0200, 0x0400, 0x0800, 0x1000,
                    0x4000}) {
                cases.add(new Case("b-flag-" + Integer.toHexString(bit), c -> setFlags(Cg.chunks(c.file("b")).get(0), bit), Map.of()));
            }
            cases.add(new Case("b-censored-no-tombstone", c -> setFlags(Cg.chunks(c.file("b")).get(0), 0x8000), Map.of()));
            cases.add(new Case("b-lfs-not-a-pointer", c -> setFlags(Cg.chunks(c.file("b")).get(0), 0x2000), Map.of()));
            cases.add(new Case("a-lfs-flag-cleared", c -> {
                for (byte[] ch : Cg.chunks(c.file("a"))) {
                    setFlags(ch, 0);
                }
            }, Map.of()));
            cases.add(new Case("a-copies-flag-only", c -> setFlags(Cg.chunks(c.file("a")).get(0), 0x1000), Map.of()));
            // an LFS revision that no changeset points to (an orphan): placed in a new file section
            cases.add(new Case("orphan-present", c -> addOrphan(c, tipNode, objX, ptrX), Map.of(sha256(objX), objX)));
            cases.add(new Case("orphan-absent", c -> addOrphan(c, tipNode, objX, ptrX), Map.of()));
            cases.add(new Case("orphan-mismatch", c -> addOrphan(c, tipNode, objY, ptrX), Map.of(sha256(objX), objX)));
            cases.add(new Case("orphan-wrong-size", c -> addOrphan(c, tipNode, objX,
                    LfsPointer.of(sha256(objX), objX.length + 1, new TreeMap<>())),
                    Map.of(sha256(objX), objX)));
            cases.add(new Case("orphan-bad-pointer", c -> {
                byte[] node = nodeOf(objX);
                Cg.chunks(addSection(c, "orphan.bin")).add(fullChunk(node, tipNode, 0x2000, "not a pointer\n".getBytes(StandardCharsets.UTF_8)));
            }, Map.of(sha256(objX), objX)));

            String[] hgs = TestHg.rustAvailable() ? new String[] {"/usr/bin/hg", TestHg.RUST} : new String[] {"/usr/bin/hg"};
            List<String> bad = new ArrayList<>();
            java.util.Set<String> observedStricter = new java.util.TreeSet<>();
            int n = 0;
            for (Case cs : cases) {
                Cg cg = Cg.parse(cgBase);
                cs.mutate().accept(cg);
                byte[] payload = cg.write();
                Path f = dir.resolve("case-" + (++n) + ".hg");
                Files.write(f, bundleFile(payload));
                for (String kind : new String[] {"plain", "off", "ext", "objs"}) {
                    String key = cs.name() + "|" + kind;
                    Path mine = newDest(dir, "mine-" + n + kind, kind, src, cs.objects());
                    boolean oursAccepts;
                    String oursMsg;
                    {
                        OpenRepo open = OpenRepo.open(mine, HgEnvironment.builder().build());
                        PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(
                                new ByteArrayInputStream(pushBody(payload))));
                        oursAccepts = !r.rejected();
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        r.writeTo(bo);
                        oursMsg = printable(bo.toByteArray());
                    }
                    String oursNodes = nodes(dir, "/usr/bin/hg", mine);
                    String want = expected(cs.name(), kind);
                    if (want == null) {
                        assertThat(oursAccepts).as(key + " 받아야 한다: " + oursMsg).isTrue();
                    } else {
                        assertThat(oursAccepts).as(key + " 거절해야 한다").isFalse();
                        assertThat(oursMsg).as(key + " 거절 글").contains(want);
                        assertThat(oursNodes).as(key + " 거절 뒤 저장소 불변").isEmpty();
                    }
                    StringBuilder line = new StringBuilder(String.format("%-28s %-5s 우리 %s", cs.name(), kind,
                            oursAccepts ? "받음" : "거절 " + oursMsg.substring(0, Math.min(100, oursMsg.length()))));
                    for (String hg : hgs) {
                        Path r = newDest(dir, "hg-" + n + kind + hg.hashCode(), kind, src, cs.objects());
                        TestHg.Out o = TestHg.runWith(hg, dir, "-R", r.toString(), "unbundle", f.toString());
                        boolean hgAccepts = o.rc() == 0;
                        String[] hl = o.out().trim().split("\n");
                        String hm = hl[hl.length - 1];
                        if (!hgAccepts) {
                            for (String l : hl) {
                                if (l.startsWith("abort")) {
                                    hm = l;
                                }
                            }
                        }
                        String hgNodes = nodes(dir, hg, r);
                        line.append(" | ").append(hg.contains("rust") ? "Rust " : "표준 ")
                                .append(hgAccepts ? "받음" : hm.substring(0, Math.min(80, hm.length())));
                        if (!hgAccepts) {
                            assertThat(hgNodes).as(key + " hg 거절 뒤 저장소 불변").isEmpty();
                        }
                        if (hgAccepts == oursAccepts) {
                            if (hgAccepts && !hgNodes.equals(oursNodes)) {
                                bad.add(key + ": 둘 다 받았으나 들어온 changeset 이 다르다");
                            }
                        } else if (hgAccepts && STRICTER.contains(key)) {
                            observedStricter.add(key);
                        } else {
                            bad.add(key + ": hg(" + hg + ") " + (hgAccepts ? "받음" : "거절") + ", 우리 " + (oursAccepts ? "받음" : "거절 " + oursMsg));
                        }
                    }
                    System.out.println("LFS flag " + line);
                }
            }
            bad.forEach(System.out::println);
            assertThat(bad).isEmpty();
            assertThat(observedStricter).as("hg 가 받고 우리가 거절한 목록").isEqualTo(STRICTER);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static byte[] nodeOf(byte[] content) {
        return sha1(new byte[20], new byte[20], content);
    }

    private static Object[] addSection(Cg c, String name) {
        Object[] sec = {name.getBytes(StandardCharsets.ISO_8859_1), new ArrayList<byte[]>()};
        c.files.add(sec);
        return sec;
    }

    /** Adds one LFS revision (node computed from nodeContent, pointer from pointer) to a new file section. No manifest points to it. */
    private static void addOrphan(Cg c, byte[] link, byte[] nodeContent, LfsPointer pointer) {
        Cg.chunks(addSection(c, "orphan.bin")).add(fullChunk(nodeOf(nodeContent), link, 0x2000, pointer.toBytes()));
    }
}
