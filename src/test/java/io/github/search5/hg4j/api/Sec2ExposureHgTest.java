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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.query.ArchiveFormat;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.BundleSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SEC-2: secret revisions named by a bundle base (S08 R-64a), markers carried by a fork (R-98a), and receiving names that would fall outside the repository on Windows (S16 P-1d). */
class Sec2ExposureHgTest {
    private static final String EV = "experimental.evolution=all";

    @TempDir
    Path work;

    @BeforeEach
    void needHg() {
        Assumptions.assumeTrue(TestHg.available());
    }

    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().strip();
    }

    private String commit(Path repo, String base, String file, String text, String... more) throws Exception {
        if (base != null) {
            hg(repo, "update", "-q", "-C", "-r", base);
        }
        Files.writeString(repo.resolve(file), text);
        String[] head = {"commit", "-q", "-A", "-m", "m-" + file, "-d", "0 0"};
        String[] args = java.util.Arrays.copyOf(head, head.length + more.length);
        System.arraycopy(more, 0, args, head.length, more.length);
        hg(repo, args);
        return hg(repo, "log", "-r", ".", "-T", "{node}");
    }

    @Test
    void bundle_base_에_secret_을_주어도_secret_은_담기지_않는다() throws Exception {
        Path src = work.resolve("src");
        hg(work, "init", src.toString());
        String root = commit(src, null, "root", "root\n");
        String secret = commit(src, root, "hidden", "SECRET-CONTENT\n", "--secret");
        String child = commit(src, secret, "hidden2", "SECRET-CHILD\n", "--secret");
        String draft = commit(src, root, "open", "open\n");
        try (Hg h = Hg.open(src)) {
            for (String base : new String[] {secret, child}) {
                for (boolean pick : new boolean[] {true, false}) {
                    Path out = work.resolve("b-" + base.substring(0, 6) + pick + ".hg");
                    var cmd = h.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2")).setBase(List.of(NodeId.fromHex(base)));
                    if (pick) {
                        cmd.setRevisions(List.of(new RevisionSelector.Node(NodeId.fromHex(draft))));
                    } else {
                        cmd.setAll(true);
                    }
                    // all ignores base (R-66a), so root is included too; the secret revisions are in neither bundle
                    assertThat(cmd.call().changesetCount()).isEqualTo(pick ? 1 : 2);
                    assertThat(Files.readString(out, StandardCharsets.ISO_8859_1)).doesNotContain("SECRET", "hidden");
                    String listed = hg(src, "debugbundle", out.toString());
                    assertThat(listed).contains(draft).doesNotContain(secret, child);
                    assertThat(listed.contains(root)).isEqualTo(!pick);
                }
            }
        }
    }

    @Test
    void fork_가_옮기는_marker_는_hg_의_clone_pull_과_같고_secret_내용은_없다() throws Exception {
        for (String version : new String[] {"1", "0"}) {
            Path src = work.resolve("src" + version);
            hg(work, "init", src.toString());
            String root = commit(src, null, "root", "root\n");
            String a = commit(src, root, "a", "SECRET-A\n", "--secret");
            String b = commit(src, root, "b", "b\n");
            String c = commit(src, root, "c", "SECRET-C\n", "--secret");
            String lone = commit(src, root, "lone", "SECRET-LONE\n", "--secret");
            String format = "format.obsstore-version=" + version;
            hg(src, "--config", EV, "--config", format, "debugobsolete", a, b, c);
            hg(src, "--config", EV, "--config", format, "debugobsolete", "--record-parents", lone);
            assertThat(Files.readAllBytes(src.resolve(".hg/store/obsstore"))[0]).isEqualTo(Byte.parseByte(version));
            hg(src, "update", "-q", "-C", "-r", root);
            Path expected = work.resolve("hg" + version);
            hg(work, "--config", EV, "clone", "-q", "-U", "--pull", src.toString(), expected.toString());
            Path dst = work.resolve("fork" + version);
            try (Hg h = Hg.open(src)) {
                h.fork().setDestination(dst).call();
            }
            // hg also carries prune markers that record the carried revision (root) as parent, but not the ones that prune a secret revision (R-98a)
            List<String> hgMarkers = hg(expected, "--config", EV, "debugobsolete").lines().toList();
            assertThat(hgMarkers).anyMatch(l -> l.startsWith(lone));
            assertThat(hg(dst, "--config", EV, "debugobsolete").lines())
                    .containsExactlyElementsOf(hgMarkers.stream().filter(l -> !l.startsWith(lone)).toList());
            assertThat(hg(dst, "--config", EV, "log", "--hidden", "-T", "{node}\n").lines()).containsExactlyInAnyOrder(root, b);
            try (var files = Files.walk(dst.resolve(".hg"))) {
                for (Path p : files.filter(Files::isRegularFile).toList()) {
                    assertThat(Files.readString(p, StandardCharsets.ISO_8859_1)).as(p.toString()).doesNotContain("SECRET", lone);
                }
            }
        }
    }

    @Test
    void 저장소_밖이_되는_이름이_든_이력은_pull_이_받지_않는다() throws Exception {
        int n = 0;
        for (String name : new String[] {"c:/x", "\\x", "a\\.. \\b", ".. /x"}) {
            Path src = work.resolve("p" + n++);
            hg(work, "init", src.toString());
            Path file = src.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x\n");
            hg(src, "commit", "-q", "-A", "-m", "bad", "-d", "0 0");
            Path dst = work.resolve("d" + n);
            hg(work, "init", dst.toString());
            Path bundle = work.resolve("b" + n + ".hg");
            hg(src, "bundle", "-q", "-a", bundle.toString());
            try (Hg h = Hg.open(dst)) {
                assertThatThrownBy(() -> h.unbundle().setSource(bundle).call()).as(name).isInstanceOf(HgException.class);
            }
            assertThat(hg(dst, "log", "-T", "{node}")).as(name).isEmpty();
        }
    }

    /**
     * The commit API never creates the names of P-1d, whereas graft and squash carry over names already present in the history (S13 C-14: names
     * that come from a parent are left as they are); this pins that behavior.
     */
    @Test
    void 저장소_밖이_되는_이름은_웹_커밋이_거절하고_graft_와_squash_는_있던_것을_옮긴다() throws Exception {
        int n = 0;
        var user = new io.github.search5.hg4j.HgUser("a");
        for (String name : new String[] {"c:/x", "\\x", "a\\.. \\b", ".. /x"}) {
            Path src = work.resolve("w" + n++);
            hg(work, "init", src.toString());
            String root = commit(src, null, "root", "root\n");
            String other = commit(src, root, "other", "o\n");
            hg(src, "update", "-q", "-C", "-r", root);
            Path file = src.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "x\n");
            hg(src, "commit", "-q", "-A", "-m", "bad", "-d", "0 0");
            NodeId bad = NodeId.fromHex(hg(src, "log", "-r", ".", "-T", "{node}"));
            NodeId destination = NodeId.fromHex(other);
            String before = hg(src, "log", "-T", "{node}\n");
            try (Hg h = Hg.open(src)) {
                assertThatThrownBy(() -> h.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Node(destination)).setUser(user)
                        .setMessage("m").addChange(new io.github.search5.hg4j.write.FileChange.Put(name,
                                io.github.search5.hg4j.FileContent.of(new byte[] {1}), null)).call())
                        .as(name).isInstanceOf(HgException.class);
                assertThat(hg(src, "log", "-T", "{node}\n")).as(name).isEqualTo(before);
                h.graft().setDestination(destination).setSources(List.of(bad)).setUser(user).call();
                h.squash().setP1(destination).setP2(bad).setUser(user).setMessage("s").call();
            }
            assertThat(hg(src, "log", "-T", "{node}\n").lines()).as(name).hasSize(5);
        }
    }

    @Test
    void 드라이브_상대_이름은_받고_커밋하지만_archive_는_거절한다() throws Exception {
        Path src = work.resolve("src");
        hg(work, "init", src.toString());
        commit(src, null, "a:b", "x\n");
        Path bundle = work.resolve("b.hg");
        hg(src, "bundle", "-q", "-a", bundle.toString());
        Path dst = work.resolve("dst");
        hg(work, "init", dst.toString());
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(bundle).call();
            assertThat(hg(dst, "files", "-r", "tip")).isEqualTo("a:b");
            NodeId tip = NodeId.fromHex(hg(dst, "log", "-r", "tip", "-T", "{node}"));
            for (ArchiveFormat type : ArchiveFormat.values()) {
                Path out = work.resolve("out-" + type);
                assertThatThrownBy(() -> h.archive().setRevision(tip).setFormat(type).setDestination(out).call()).as(type.name())
                        .isInstanceOf(HgException.class);
                assertThat(out).as(type.name()).doesNotExist();
            }
        }
    }

    /** A prune marker that records a carried revision as its parent is carried like hg does, and the chain of that prune is followed (S08 R-98a); only prunes of secret revisions are dropped. */
    @Test
    void fork_는_옮기는_개정을_부모로_적은_prune_marker_를_옮긴다() throws Exception {
        for (String version : new String[] {"1", "0"}) {
            Path src = work.resolve("psrc" + version);
            hg(work, "init", src.toString());
            String root = commit(src, null, "root", "root\n");
            String p = commit(src, root, "p", "p\n");
            String q = commit(src, p, "q", "q\n");
            String hidden = commit(src, root, "s", "s\n", "--secret");
            String r = commit(src, root, "r", "r\n");
            String y = commit(src, root, "y", "y\n", "--secret");
            String format = "format.obsstore-version=" + version;
            for (String pruned : new String[] {p, q, hidden}) {
                hg(src, "--config", EV, "--config", format, "debugobsolete", "--record-parents", pruned);
            }
            // a rewrite whose successor lies outside the carried set is not carried, even if parents are recorded
            hg(src, "--config", EV, "--config", format, "debugobsolete", "--record-parents", r, y);
            hg(src, "update", "-q", "-C", "-r", root);
            Path expected = work.resolve("phg" + version);
            hg(work, "--config", EV, "clone", "-q", "-U", "--pull", src.toString(), expected.toString());
            Path dst = work.resolve("pfork" + version);
            try (Hg h = Hg.open(src)) {
                h.fork().setDestination(dst).call();
            }
            List<String> hgMarkers = hg(expected, "--config", EV, "debugobsolete").lines().toList();
            assertThat(hgMarkers).anyMatch(l -> l.startsWith(p)).anyMatch(l -> l.startsWith(q))
                    .anyMatch(l -> l.startsWith(hidden)).noneMatch(l -> l.startsWith(r));
            assertThat(hg(dst, "--config", EV, "debugobsolete").lines())
                    .containsExactlyInAnyOrderElementsOf(hgMarkers.stream().filter(l -> !l.startsWith(hidden)).toList());
        }
    }

    /** A marker written with 32-byte nodes (flag 2) does not stop the fork from succeeding: the outgoing hook runs once and that marker is not carried. */
    @Test
    void fork_의_32바이트_node_marker_와_outgoing_훅() throws Exception {
        Path src = work.resolve("sha256");
        hg(work, "init", src.toString());
        commit(src, null, "root", "root\n");
        commit(src, null, "h", "h\n", "--secret");
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
        out.writeByte(1);
        out.writeInt(4 + 8 + 2 + 2 + 3 + 32 + 32);
        out.writeDouble(0);
        out.writeShort(0);
        out.writeShort(2);
        out.writeByte(1);
        out.writeByte(3);
        out.writeByte(0);
        out.write(new byte[32]);
        byte[] successor = new byte[32];
        java.util.Arrays.fill(successor, (byte) 7);
        out.write(successor);
        Files.write(src.resolve(".hg/store/obsstore"), bytes.toByteArray());
        Files.writeString(src.resolve(".hg/hgrc"), "[hooks]\npreoutgoing = echo pre $HG_SOURCE >> ../outlog\n"
                + "outgoing = echo out $HG_SOURCE >> ../outlog\n");
        Path dst = work.resolve("sha256fork");
        try (Hg h = Hg.open(src)) {
            h.fork().setDestination(dst).call();
        }
        assertThat(Files.readAllLines(work.resolve("outlog"))).containsExactly("pre clone", "out clone");
        assertThat(dst.resolve(".hg/store/obsstore")).doesNotExist();
    }
}
