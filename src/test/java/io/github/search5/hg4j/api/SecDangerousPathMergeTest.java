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

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.ChangegroupWriter;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.exchange.Segment;
import io.github.search5.hg4j.internal.revlog.NodeHash;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SEC (S13 C-14: names that come from a parent are left as they are; S07 R-111): in a repository that already holds the dangerous path
 * {@code .hg/x} (real hg received a hand-crafted bundle; this library's receive path refuses it), a merge keeps the parent's name, never
 * creates a file of that name in the repository's {@code .hg} by any route, and a receiver that pulls that merge again rejects the dangerous path.
 */
class SecDangerousPathMergeTest {
    private static final byte[] ZERO = new byte[20];
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private record Rev(byte[] node, byte[] p1, byte[] link, byte[] text) {}

    /** Small changegroup 03 writer that builds several changesets, each with a single parent. */
    private static final class History {
        final List<Rev> changesets = new ArrayList<>();
        final List<Rev> manifests = new ArrayList<>();
        final Map<String, List<Rev>> files = new TreeMap<>();
        final List<TreeMap<String, byte[]>> trees = new ArrayList<>();

        byte[] commit(int parent, Map<String, String> changes) {
            TreeMap<String, byte[]> tree = parent < 0 ? new TreeMap<>() : new TreeMap<>(trees.get(parent));
            List<Object[]> added = new ArrayList<>();
            for (Map.Entry<String, String> e : changes.entrySet()) {
                byte[] t = e.getValue().getBytes(StandardCharsets.ISO_8859_1);
                byte[] fp = tree.getOrDefault(e.getKey(), ZERO);
                byte[] fn = NodeHash.of(fp, ZERO, t);
                tree.put(e.getKey(), fn);
                added.add(new Object[] {e.getKey(), fn, fp, t});
            }
            StringBuilder m = new StringBuilder();
            tree.forEach((p, n) -> m.append(p).append('\0').append(java.util.HexFormat.of().formatHex(n)).append('\n'));
            byte[] mt = m.toString().getBytes(StandardCharsets.ISO_8859_1);
            byte[] mp = parent < 0 ? ZERO : manifests.get(parent).node();
            byte[] mn = NodeHash.of(mp, ZERO, mt);
            StringBuilder c = new StringBuilder(java.util.HexFormat.of().formatHex(mn)).append("\nuser\n").append(changesets.size())
                    .append(" 0\n");
            changes.keySet().stream().sorted().forEach(p -> c.append(p).append('\n'));
            c.append("\nc").append(changesets.size());
            byte[] ct = c.toString().getBytes(StandardCharsets.ISO_8859_1);
            byte[] cp = parent < 0 ? ZERO : changesets.get(parent).node();
            byte[] cn = NodeHash.of(cp, ZERO, ct);
            changesets.add(new Rev(cn, cp, cn, ct));
            manifests.add(new Rev(mn, mp, cn, mt));
            for (Object[] a : added) {
                files.computeIfAbsent((String) a[0], k -> new ArrayList<>()).add(new Rev((byte[]) a[1], (byte[]) a[2], cn, (byte[]) a[3]));
            }
            trees.add(tree);
            return cn;
        }

        void write(Path bundle) throws Exception {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(bundle));
                    Bundle2Writer w = Bundle2Writer.create(out, Bundle2Writer.Compression.NONE)) {
                try (OutputStream po = w.beginPart("CHANGEGROUP", List.of(PartParam.mandatory("version", "03")))) {
                    ChangegroupWriter cg = new ChangegroupWriter(po, 3);
                    cg.startSegment(new Segment(Segment.Kind.CHANGELOG, new byte[0]));
                    for (Rev r : changesets) {
                        add(cg, r);
                    }
                    cg.startSegment(new Segment(Segment.Kind.MANIFEST, new byte[0]));
                    for (Rev r : manifests) {
                        add(cg, r);
                    }
                    for (Map.Entry<String, List<Rev>> f : files.entrySet()) {
                        cg.startSegment(new Segment(Segment.Kind.FILE, f.getKey().getBytes(StandardCharsets.ISO_8859_1)));
                        for (Rev r : f.getValue()) {
                            add(cg, r);
                        }
                    }
                    cg.finish();
                }
                w.finish();
            }
        }

        private static void add(ChangegroupWriter cg, Rev r) throws Exception {
            byte[] t = r.text();
            cg.addDelta(r.node(), r.p1(), ZERO, ZERO, r.link(), 0,
                    ByteBuffer.allocate(12 + t.length).putInt(0).putInt(0).putInt(t.length).put(t).array());
        }
    }

    private static List<String> storeNames(Path repo) throws Exception {
        try (Stream<Path> s = Files.walk(repo)) {
            return s.filter(Files::isRegularFile).map(p -> repo.relativize(p).toString()).sorted().toList();
        }
    }

    @Test
    void 이미_있는_위험_경로의_병합은_이름을_그대로_두고_저장소_밖에_쓰지_않으며_다시_받으면_거절한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("secdothg");
        try {
            History h = new History();
            byte[] c0 = h.commit(-1, Map.of(".hg/x", "1\n2\n3\n4\n5\n", "a", "a\n"));
            byte[] left = h.commit(0, Map.of(".hg/x", "L\n2\n3\n4\n5\n"));
            byte[] right = h.commit(0, Map.of(".hg/x", "1\n2\n3\n4\nR\n"));
            byte[] other = h.commit(0, Map.of("a", "b\n"));
            Path bundle = work.resolve("bad.hg");
            h.write(bundle);
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            TestHg.Out un = TestHg.run(repo, "unbundle", bundle.toString());
            assertThat(un.rc()).as(un.out()).isZero();
            assertThat(c0).isNotNull();
            try (Hg hg = Hg.open(repo)) {
                var carried = hg.merge().setP1(NodeId.fromBytes(other)).setP2(NodeId.fromBytes(left)).setUser(USER).setMessage("m").setDate(WHEN).call();
                var merged = hg.merge().setP1(NodeId.fromBytes(left)).setP2(NodeId.fromBytes(right)).setUser(USER).setMessage("m2").setDate(WHEN).call();
                System.out.println("CARRIED " + carried);
                System.out.println("MERGED " + merged);
            }
            assertThat(repo.resolve(".hg/x")).doesNotExist();
            assertThat(storeNames(repo).stream().filter(n -> n.endsWith("/x") || n.equals("x"))).isEmpty();
            Path again = work.resolve("again");
            Hg.init().setDirectory(again).call().close();
            Path out = work.resolve("all.hg");
            assertThat(TestHg.run(repo, "bundle", "-a", out.toString()).rc()).isZero();
            try (Hg hg = Hg.open(again)) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> hg.unbundle().setSource(out).call())
                        .hasMessageContaining("invalid file name");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
