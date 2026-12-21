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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** S13 X-8a (the {@code pretxncommit} environment for graft, tag and signing commits) and S12 S-11a ({@code .hgsigs} tracked by LFS). */
class IMergeSignHookLfsTest {
    private static final HgUser USER = new HgUser("s <s@example.test>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static Hg open(Path r) throws Exception {
        return Hg.open(r, OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build()));
    }

    private static NodeId node(SigLab lab, Path r, String rev) throws Exception {
        return NodeId.fromHex(lab.hgOut(r, null, "log", "-r", rev, "-T", "{node}").strip());
    }

    private static byte[] signature(KeyForge.Forged key, String target) throws Exception {
        return KeyForge.sign(key.signing(), 0, (target + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void X_8a_graft_태그_서명의_pretxncommit_에는_트랜잭션_이름이_없다() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            Path r = lab.newRepo("hooks");
            lab.hgOut(r, null, "update", "-q", "0");
            Files.writeString(r.resolve("side"), "s\n");
            lab.hgOut(r, null, "commit", "-A", "-m", "side", "-d", "1700000002 0");
            Files.writeString(r.resolve(".hg/h.sh"), "echo \"$1 txnname=[$HG_TXNNAME] txnid=[$HG_TXNID] node=[$HG_NODE]\" >> .hg/hooklog\n");
            Files.writeString(r.resolve(".hg/hgrc"), "[hooks]\npretxncommit = sh .hg/h.sh pretxncommit\npretxnopen = sh .hg/h.sh pretxnopen\n");
            NodeId tip = node(lab, r, "1");
            NodeId side = node(lab, r, "2");
            try (Hg hg = open(r)) {
                hg.graft().setDestination(tip).setSources(List.of(side)).setUser(USER).setDate(WHEN).call();
            }
            try (Hg hg = open(r)) {
                hg.tag().setParent(new ParentSpec.Node(side)).setNames(List.of("v1")).setTarget(tip).setUser(USER).setDate(WHEN).call();
            }
            NodeId tagged = node(lab, r, "tip");
            try (Hg hg = open(r)) {
                hg.sign().setParent(new ParentSpec.Node(tagged)).setTargets(List.of(side)).setUser(USER).setDate(WHEN)
                        .setSignatures(List.of(signature(key, side.toHex()))).call();
            }
            List<String> log = Files.readAllLines(r.resolve(".hg/hooklog"));
            List<String> commits = log.stream().filter(l -> l.startsWith("pretxncommit ")).toList();
            assertThat(commits).hasSize(3).allSatisfy(l -> assertThat(l).contains("txnname=[] txnid=[]").doesNotContain("node=[]"));
            assertThat(log.stream().filter(l -> l.startsWith("pretxnopen ")).toList()).containsExactly(
                    log.get(0), log.get(2), log.get(4));
            assertThat(log.get(0)).contains("txnname=[graft]");
            assertThat(log.get(2)).contains("txnname=[commit]");
            assertThat(log.get(4)).contains("txnname=[commit]");
        }
    }

    private static List<String> objects(Path r) throws IOException {
        Path dir = r.resolve(".hg/store/lfs/objects");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(dir)) {
            List<String> out = new ArrayList<>(s.filter(Files::isRegularFile).map(p -> dir.relativize(p).toString()).toList());
            out.sort(null);
            return out;
        }
    }

    @Test
    void S_11a_hgsigs_가_LFS_추적_대상이면_hg_의_LFS_개정과_같다() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            var key = KeyForge.ring("k <k@example.test>", KeyForge.Sub.NONE);
            byte[] sig0 = signature(key, lab.node0);
            byte[] sig1 = signature(key, lab.node1);
            String line0 = lab.node0 + " 0 " + SigLab.b64(sig0) + "\n";
            String line1 = lab.node1 + " 0 " + SigLab.b64(sig1) + "\n";
            String[] tracks = {"all()", "size(\">" + (line0.length() + 10) + "B\")", "none()"};
            for (int i = 0; i < tracks.length; i++) {
                Path ours = lab.newRepo("lfs-lib" + i);
                Path theirs = lab.newRepo("lfs-hg" + i);
                for (Path r : new Path[] {ours, theirs}) {
                    Files.writeString(r.resolve(".hg/hgrc"), "[extensions]\nlfs=\n");
                    Files.writeString(r.resolve(".hglfs"), "[track]\n**.hgsigs = " + tracks[i] + "\n");
                    lab.hgOut(r, null, "commit", "-A", "-m", "track", "-d", "1700000002 0");
                }
                String text = "";
                for (String[] step : new String[][] {{line0, lab.node0}, {line1, lab.node1}}) {
                    byte[] sig = step[1].equals(lab.node0) ? sig0 : sig1;
                    try (Hg hg = open(ours)) {
                        hg.sign().setParent(new ParentSpec.Node(node(lab, ours, "tip"))).setTargets(List.of(NodeId.fromHex(step[1])))
                                .setUser(USER).setDate(WHEN).setSignatures(List.of(sig)).call();
                    }
                    text += step[0];
                    Files.writeString(theirs.resolve(".hgsigs"), text);
                    lab.hgOut(theirs, null, "commit", "-A", "-m", "sig", "-d", "1700000003 0");
                }
                String[] index = {"debugindex", ".hgsigs", "-T", "{rev} {node} {p1} {p2}\\n"};
                assertThat(lab.hgOut(ours, null, index)).as(tracks[i]).isEqualTo(lab.hgOut(theirs, null, index));
                for (String rev : new String[] {"0", "1"}) {
                    assertThat(lab.hgOut(ours, null, "debugdata", ".hgsigs", rev)).as(tracks[i]).isEqualTo(lab.hgOut(theirs, null, "debugdata", ".hgsigs", rev));
                }
                assertThat(revisionFlags(ours)).as(tracks[i]).isEqualTo(revisionFlags(theirs));
                assertThat(objects(ours)).as(tracks[i]).isEqualTo(objects(theirs));
                assertThat(lab.hgOut(ours, null, "cat", "-r", "tip", ".hgsigs")).as(tracks[i]).isEqualTo(text);
            }
        }
    }

    /** The flags of each revision of the {@code .hgsigs} filelog (inline). */
    private static List<Integer> revisionFlags(Path r) throws IOException {
        byte[] b = Files.readAllBytes(r.resolve(".hg/store/data/~2ehgsigs.i"));
        List<Integer> out = new ArrayList<>();
        for (int pos = 0; pos < b.length;) {
            java.nio.ByteBuffer e = java.nio.ByteBuffer.wrap(b, pos, 64);
            out.add(e.getShort(pos + 6) & 0xffff);
            pos += 64 + e.getInt(pos + 8);
        }
        return out;
    }
}
