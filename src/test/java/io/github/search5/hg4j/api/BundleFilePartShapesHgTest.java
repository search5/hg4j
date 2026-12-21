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

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3b2-18 (S04, S07): the shapes of the {@code bookmarks} part and of extra parts such as an advisory {@code obsmarkers} part in a bundle file. A bundle2 file made by a real
 * hg ({@code hg bundle -a --type none-v2}) is edited part by part with {@link Bundle2Edit}; the result of a real hg {@code unbundle} into an empty repository is compared with this
 * library's {@code unbundle} result (outcome, revisions, bookmarks, number of obsolete markers).
 */
class BundleFilePartShapesHgTest {
    private static Path work;
    private static byte[] base;
    private static String tip;

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("bundlepart-");
        Path src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 3; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        tip = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
        Path b = work.resolve("base.hg");
        assertThat(TestHg.run(src, "bundle", "-a", "--type", "none-v2", b.toString()).rc()).isZero();
        base = Files.readAllBytes(b);
    }

    @AfterAll
    static void clean() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs, String bookmarks, String markers) {}

    private static byte[] mark(byte[] node, String name, int declaredLen) {
        byte[] n = name.getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer b = ByteBuffer.allocate(20 + 2 + n.length);
        b.put(node).putShort((short) declaredLen).put(n);
        return b.array();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static Bundle2Edit.P part(String type, byte[] payload) {
        Bundle2Edit.P p = new Bundle2Edit.P();
        p.type = type;
        p.id = 9;
        p.payload = payload;
        return p;
    }

    private static Map<String, Consumer<Bundle2Edit.Stream>> cases() {
        byte[] t = HexFormat.of().parseHex(tip);
        byte[] unknown = HexFormat.of().parseHex("ee".repeat(20));
        Map<String, Consumer<Bundle2Edit.Stream>> m = new LinkedHashMap<>();
        m.put("ok", s -> { });
        m.put("bm-advisory", s -> s.parts().add(part("bookmarks", mark(t, "mk", 2))));
        m.put("bm-mandatory", s -> s.parts().add(part("BOOKMARKS", mark(t, "mk", 2))));
        m.put("bm-unknown-node", s -> s.parts().add(part("bookmarks", mark(unknown, "mk", 2))));
        m.put("bm-empty-name", s -> s.parts().add(part("bookmarks", mark(t, "", 0))));
        m.put("bm-truncated-name", s -> s.parts().add(part("bookmarks", mark(t, "mk", 5))));
        m.put("bm-truncated-node", s -> s.parts().add(part("bookmarks", new byte[10])));
        m.put("bm-truncated-len", s -> s.parts().add(part("bookmarks", cat(t, new byte[] {0}))));
        m.put("bm-empty-payload", s -> s.parts().add(part("bookmarks", new byte[0])));
        m.put("bm-duplicate", s -> s.parts().add(part("bookmarks", cat(mark(t, "mk", 2), mark(t, "mk", 2)))));
        m.put("bm-two-names", s -> s.parts().add(part("bookmarks", cat(mark(t, "mk", 2), mark(t, "nm", 2)))));
        m.put("bm-nul-name", s -> s.parts().add(part("bookmarks", mark(t, "m\0k", 3))));
        m.put("bm-trailing-garbage", s -> s.parts().add(part("bookmarks", cat(mark(t, "mk", 2), new byte[] {1, 2, 3}))));
        m.put("bm-before-changegroup", s -> s.parts().add(0, part("bookmarks", mark(t, "mk", 2))));
        m.put("bm-name-tip", s -> s.parts().add(part("bookmarks", mark(t, "tip", 3))));
        m.put("bm-null-node", s -> s.parts().add(part("bookmarks", mark(new byte[20], "mk", 2))));
        m.put("obs-advisory-empty", s -> s.parts().add(part("obsmarkers", new byte[0])));
        m.put("obs-advisory-garbage", s -> s.parts().add(part("obsmarkers", new byte[] {1, 2, 3, 4, 5})));
        m.put("obs-advisory-version-99", s -> s.parts().add(part("obsmarkers", new byte[] {99, 0, 0})));
        m.put("obs-advisory-version-1-only", s -> s.parts().add(part("obsmarkers", new byte[] {1})));
        m.put("obs-mandatory-empty", s -> s.parts().add(part("OBSMARKERS", new byte[0])));
        m.put("obs-mandatory-garbage", s -> s.parts().add(part("OBSMARKERS", new byte[] {1, 2, 3})));
        // U-S08-10: a bundle that has obsmarkers but no changegroup
        m.put("only-obs-advisory", s -> {
            s.parts().clear();
            s.parts().add(part("obsmarkers", new byte[] {1}));
        });
        m.put("only-obs-mandatory", s -> {
            s.parts().clear();
            s.parts().add(part("OBSMARKERS", new byte[] {1}));
        });
        m.put("hgtagsfnodes-garbage", s -> s.parts().add(part("hgtagsfnodes", new byte[] {1, 2, 3})));
        m.put("hgtagsfnodes-mandatory", s -> s.parts().add(part("HGTAGSFNODES", new byte[] {1, 2, 3})));
        m.put("output-advisory", s -> s.parts().add(part("output", "hello\n".getBytes(StandardCharsets.ISO_8859_1))));
        m.put("listkeys-bad", s -> {
            Bundle2Edit.P p = part("listkeys", new byte[] {1, 2, 3});
            p.mand.add(new String[] {"namespace", "bookmarks"});
            s.parts().add(p);
        });
        m.put("listkeys-no-namespace", s -> s.parts().add(part("listkeys", new byte[0])));
        m.put("phase-heads-extra-node", s -> s.parts().add(part("phase-heads", cat(ByteBuffer.allocate(4).putInt(1).array(), t))));
        m.put("phase-heads-unknown-node", s -> s.parts().add(part("phase-heads", cat(ByteBuffer.allocate(4).putInt(1).array(), unknown))));
        for (int ph : new int[] {0, 2, 3, 5, -1}) {
            m.put("phase-heads-phase-" + ph, s -> s.parts().add(part("phase-heads", cat(ByteBuffer.allocate(4).putInt(ph).array(), t))));
        }
        m.put("phase-heads-null-node", s -> s.parts().add(part("phase-heads", cat(ByteBuffer.allocate(4).putInt(1).array(), new byte[20]))));
        m.put("phase-heads-before-changegroup", s -> s.parts().add(0, part("phase-heads", cat(ByteBuffer.allocate(4).putInt(1).array(), t))));
        m.put("phase-heads-trailing", s -> s.parts().add(part("phase-heads", cat(ByteBuffer.allocate(4).putInt(1).array(), t, new byte[] {1}))));
        m.put("unknown-advisory", s -> s.parts().add(part("zzunknown", new byte[] {1})));
        m.put("unknown-mandatory", s -> s.parts().add(part("ZZUNKNOWN", new byte[] {1})));
        return m;
    }

    private static final String BM = "의도한 차이(S08 R-74, D-26): unbundle 은 bookmarks 파트의 형식만 검사하고 bookmark 를 만들거나 옮기거나 지우지 않는다. 실제 hg 는 파트의 bookmark 를 적용한다(관찰)";

    private static final Map<String, String> DIFFERENT = new LinkedHashMap<>();

    static {
        for (String n : new String[] {"bm-advisory", "bm-mandatory", "bm-empty-name", "bm-duplicate", "bm-two-names", "bm-nul-name",
                "bm-before-changegroup", "bm-name-tip", "bm-null-node"}) {
            DIFFERENT.put(n, BM);
        }
    }

    private static Obs observe(Path dst, boolean ok) throws Exception {
        String revs = TestHg.run(dst, "log", "-T", "{rev}:{phase} ").out().trim();
        String bms = TestHg.run(dst, "bookmarks", "-T", "{bookmark} ").out().trim();
        String obs = Long.toString(TestHg.run(dst, "debugobsolete").out().lines().filter(l -> !l.isBlank()).count());
        return new Obs(ok, revs, bms, obs);
    }

    @Test
    void bundleFileExtraPartsAreHandledLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, Consumer<Bundle2Edit.Stream>> c : cases().entrySet()) {
            Bundle2Edit.Stream s = Bundle2Edit.parse(Bundle2Edit.parse(base).params().length >= 0 ? stripCompression(base) : base);
            Bundle2Edit.Stream t = new Bundle2Edit.Stream(s.params(), new ArrayList<>(s.parts()));
            c.getValue().accept(t);
            Path f = work.resolve("f-" + c.getKey() + ".hg");
            Files.write(f, Bundle2Edit.write(t));
            Path hd = work.resolve("h-" + c.getKey());
            assertThat(TestHg.run(work, "init", hd.toString()).rc()).isZero();
            boolean hok = TestHg.run(work, "-R", hd.toString(), "unbundle", f.toString()).rc() == 0;
            Obs h = observe(hd, hok);
            Path od = work.resolve("o-" + c.getKey());
            assertThat(TestHg.run(work, "init", od.toString()).rc()).isZero();
            boolean ok = true;
            try (Hg g = Hg.open(od)) {
                g.unbundle().setSource(f).call();
            } catch (Throwable e) {
                ok = false;
            }
            Obs o = observe(od, ok);
            System.err.println(c.getKey() + " hg=" + h + " ours=" + o);
            if (!h.equals(o) && !DIFFERENT.containsKey(c.getKey())) {
                diffs.append(c.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }

    /** S04 E-93, S08 R-75a (U-S04-8): text in the {@code output} part of a bundle file is reported with the {@code remote: } prefix, as hg does. */
    @Test
    void outputPartsOfABundleFileAreReportedLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Bundle2Edit.Stream s = Bundle2Edit.parse(base);
        List<Bundle2Edit.P> parts = new ArrayList<>(s.parts());
        parts.add(0, part("output", "first\n".getBytes(StandardCharsets.UTF_8)));
        parts.add(part("OUTPUT", "two\nno newline \u00e9".getBytes(StandardCharsets.UTF_8)));
        parts.get(parts.size() - 1).id = 10;
        parts.get(0).id = 11;
        Path f = work.resolve("f-remote-output.hg");
        Files.write(f, Bundle2Edit.write(new Bundle2Edit.Stream(s.params(), parts)));
        Path hd = work.resolve("h-remote-output");
        assertThat(TestHg.run(work, "init", hd.toString()).rc()).isZero();
        TestHg.Out hg = TestHg.run(work, "-R", hd.toString(), "unbundle", f.toString());
        assertThat(hg.rc()).as(hg.out()).isZero();
        List<String> want = hg.out().lines().filter(l -> l.startsWith("remote: ")).toList();
        assertThat(want).hasSize(3);
        Path od = work.resolve("o-remote-output");
        assertThat(TestHg.run(work, "init", od.toString()).rc()).isZero();
        List<String> got = new ArrayList<>();
        try (Hg g = Hg.open(od)) {
            g.unbundle().setSource(f).setProgressMonitor(new io.github.search5.hg4j.HgProgressMonitor() {
                @Override
                public void remoteOutput(String line) {
                    got.add(line);
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }
            }).call();
        }
        assertThat(got).isEqualTo(want);
    }

    private static byte[] stripCompression(byte[] b) {
        return b;
    }
}
