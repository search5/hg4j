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
package io.github.search5.hg4j.internal.nodemap;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.repo.NodemapMode;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The two modes for a damaged persistent nodemap (S01 F-74, 00 3.4) and verify's report (S15 V-8b). An implementation test with no golden values. The default mode ignores the damage and answers
 * from the index; strict mode ends with {@code CORRUPT} for damage that breaks the trie (the first 12 bytes of the root block set to 0xff, or the whole file zeroed), but behaves normally for
 * docket garbage and for a deleted data file.
 */
class StrictNodemapTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");

    private static OpenOptions options(boolean strict) {
        return OpenOptions.defaults().environment(HgEnvironment.builder().strictNodemap(strict)
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** Builds a nodemap repository with 15 revisions and returns the list of nodes. */
    private static List<NodeId> build(Path dir) throws Exception {
        List<NodeId> nodes = new ArrayList<>();
        try (Hg hg = Hg.init().setDirectory(dir)
                .setFormat(RepositoryFormat.builder().nodemap(NodemapMode.PERSISTENT).build()).setOptions(options(false)).call()) {
            NodeId prev = null;
            for (int i = 0; i < 15; i++) {
                var c = hg.commit().setParent(prev == null ? new ParentSpec.Root() : new ParentSpec.Node(prev)).setUser(USER)
                        .setMessage("c" + i).setDate(OffsetDateTime.of(2023, 1, 1 + i, 0, 0, 0, 0, ZoneOffset.UTC))
                        .addChange(new FileChange.Put("f", FileContent.of(("v" + i + "\n").getBytes(StandardCharsets.UTF_8)), null))
                        .call();
                prev = c.node();
                nodes.add(prev);
            }
        }
        return nodes;
    }

    /** The data file the docket points to (a file with an old uid may remain). */
    private static Path dataFile(Path dir) throws IOException {
        byte[] docket = Files.readAllBytes(dir.resolve(".hg/store/00changelog.n"));
        String uid = new String(docket, 34, docket[1] & 0xff, StandardCharsets.ISO_8859_1);
        return dir.resolve(".hg/store/00changelog-" + uid + ".nd");
    }

    private enum Damage { ROOT_FF, ZEROS, DOCKET_GARBAGE, DATA_DELETED }

    private static void damage(Path dir, Damage d) throws IOException {
        Path nd = dataFile(dir);
        switch (d) {
            case ROOT_FF -> {
                byte[] b = Files.readAllBytes(nd);
                Arrays.fill(b, b.length - 64, b.length - 52, (byte) 0xff); // the first 12 bytes of the root (last) block
                Files.write(nd, b);
            }
            case ZEROS -> Files.write(nd, new byte[(int) Files.size(nd)]);
            case DOCKET_GARBAGE -> Files.write(dir.resolve(".hg/store/00changelog.n"), "garbage garbage garbage garbage garbage"
                    .getBytes(StandardCharsets.US_ASCII));
            case DATA_DELETED -> Files.delete(nd);
        }
    }

    /** Resolves every node. Returns the list of error kinds (successful lookups add nothing); a wrong answer raises an AssertionError. */
    private static List<HgErrorKind> lookups(Path dir, List<NodeId> nodes, boolean strict) throws Exception {
        List<HgErrorKind> errors = new ArrayList<>();
        try (Hg hg = Hg.open(dir, options(strict))) {
            for (NodeId n : nodes) {
                try {
                    assertThat(hg.resolve().setSelector(new RevisionSelector.Node(n)).call()).isEqualTo(n);
                } catch (HgRepositoryException e) {
                    errors.add(e.kind());
                }
            }
        }
        return errors;
    }

    @Test
    void 만든_저장소의_nodemap_은_두_모드_모두_정상이다() throws Exception {
        Path work = SafeFiles.newTempDir("sn");
        try {
            Path dir = work.resolve("r");
            List<NodeId> nodes = build(dir);
            assertThat(Files.exists(dir.resolve(".hg/store/00changelog.n"))).isTrue();
            assertThat(lookups(dir, nodes, false)).isEmpty();
            assertThat(lookups(dir, nodes, true)).isEmpty();
            try (Hg hg = Hg.open(dir, options(true))) {
                var r = hg.verify().call();
                assertThat(r.errorCount()).isZero();
                assertThat(r.warningCount()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 기본_모드는_손상을_무시하고_색인으로_답하며_verify_가_경고한다() throws Exception {
        for (Damage d : Damage.values()) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                assertThat(lookups(dir, nodes, false)).as(d.name()).isEmpty();
                try (Hg hg = Hg.open(dir, options(false))) {
                    var r = hg.verify().call();
                    assertThat(r.errorCount()).as(d.name() + " 오류").isZero();
                    assertThat(r.warningCount()).as(d.name() + " 경고 " + r.problems()).isGreaterThan(0);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void 엄격_모드는_trie_가_어긋난_손상에서_CORRUPT_로_끝난다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                List<HgErrorKind> errors = lookups(dir, nodes, true);
                assertThat(errors).as(d.name()).isNotEmpty().containsOnly(HgErrorKind.CORRUPT);
                // the repository is unchanged: the default mode still reads it
                assertThat(lookups(dir, nodes, false)).as(d.name() + " 기본 모드").isEmpty();
                // verify reports damage that aborts reading as an error (S15 V-8b: in strict mode, damage that aborts reading counts as an error)
                try (Hg hg = Hg.open(dir, options(true))) {
                    assertThat(hg.verify().call().errorCount()).as(d.name() + " verify 오류").isGreaterThan(0);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /**
     * Pins down how verify counts damage that aborts reading in strict mode (a trie mismatch).
     * It counts as an error (no separate warning line is added). Real hg 7.2 (Python build) reports nothing for this damage in verify, while the Rust 7.2.4 build aborts verify with
     * {@code abort: 00changelog@<node>: no node}; strict mode is an error in the direction of the Rust build.
     * In the default mode the same damage counts only as a warning.
     */
    @Test
    void 엄격_모드의_verify_는_trie_어긋남을_오류로만_세고_기본_모드는_경고로만_센다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                build(dir);
                damage(dir, d);
                try (Hg hg = Hg.open(dir, options(true))) {
                    var r = hg.verify().call();
                    assertThat(r.errorCount()).as(d.name() + " 엄격 오류 " + r.problems()).isGreaterThan(0);
                    assertThat(r.warningCount()).as(d.name() + " 엄격 경고 " + r.problems()).isZero();
                    assertThat(r.problems()).as(d.name()).anyMatch(x -> x.toString().contains("persistent nodemap"));
                }
                try (Hg hg = Hg.open(dir, options(false))) {
                    var r = hg.verify().call();
                    assertThat(r.errorCount()).as(d.name() + " 기본 오류 " + r.problems()).isZero();
                    assertThat(r.warningCount()).as(d.name() + " 기본 경고 " + r.problems()).isGreaterThan(0);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    @Test
    void 엄격_모드에서도_도킷_쓰레기와_데이터_파일_삭제는_정상이고_경고만_난다() throws Exception {
        for (Damage d : new Damage[] {Damage.DOCKET_GARBAGE, Damage.DATA_DELETED}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                assertThat(lookups(dir, nodes, true)).as(d.name()).isEmpty();
                try (Hg hg = Hg.open(dir, options(true))) {
                    var r = hg.verify().call();
                    assertThat(r.errorCount()).as(d.name() + " 오류").isZero();
                    assertThat(r.warningCount()).as(d.name() + " 경고 " + r.problems()).isGreaterThan(0);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** Strict mode also applies to the write path inside a transaction (the revlog that StoreWriter opens). */
    @Test
    void 엄격_모드는_쓰기_트랜잭션_안의_node_찾기에도_걸린다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                var layout = io.github.search5.hg4j.internal.store.RepoLayout.open(dir);
                for (boolean strict : new boolean[] {false, true}) {
                    try (var tx = io.github.search5.hg4j.internal.txn.Transaction.open(layout, "commit", List.of(), 0)) {
                        var sw = new io.github.search5.hg4j.internal.write.StoreWriter(tx, strict);
                        int bad = 0;
                        for (NodeId n : nodes) {
                            try {
                                assertThat(sw.find("00changelog.i", n.toBytes())).isGreaterThanOrEqualTo(0);
                            } catch (RuntimeException e) {
                                bad++;
                                assertThat(e).as(d.name()).isInstanceOf(java.io.UncheckedIOException.class);
                                assertThat(e.getCause()).isInstanceOf(io.github.search5.hg4j.internal.error.RepoFormatException.class);
                            }
                        }
                        if (strict) {
                            assertThat(bad).as(d.name() + " 엄격").isGreaterThan(0);
                        } else {
                            assertThat(bad).as(d.name() + " 기본").isZero();
                        }
                    }
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** In strict mode a commit through the public API that meets a damaged trie ends with CORRUPT and leaves the repository unchanged. */
    @Test
    void 엄격_모드의_커밋은_손상된_trie_에서_CORRUPT_로_끝나고_저장소는_그대로이다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                byte[] before = Files.readAllBytes(dir.resolve(".hg/store/00changelog.i"));
                try (Hg hg = Hg.open(dir, options(true))) {
                    var cmd = hg.commit().setParent(new ParentSpec.Node(nodes.get(nodes.size() - 1))).setUser(USER)
                            .setMessage("more").setDate(OffsetDateTime.of(2023, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                            .addChange(new FileChange.Put("g", FileContent.of("g\n".getBytes(StandardCharsets.UTF_8)), null));
                    assertThat(org.assertj.core.api.Assertions.catchThrowable(cmd::call)).as(d.name())
                            .isInstanceOfSatisfying(HgRepositoryException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CORRUPT));
                }
                assertThat(Files.readAllBytes(dir.resolve(".hg/store/00changelog.i"))).as(d.name() + " 그대로").isEqualTo(before);
                assertThat(Files.exists(dir.resolve(".hg/store/journal"))).as(d.name() + " journal").isFalse();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** Strict mode also applies to the bundle-making path that the server serves (BundleMaker). */
    @Test
    void 엄격_모드는_번들_만들기의_node_찾기에도_걸린다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                List<NodeId> nodes = build(dir);
                damage(dir, d);
                var layout = io.github.search5.hg4j.internal.store.RepoLayout.open(dir);
                List<byte[]> sel = new ArrayList<>();
                for (NodeId n : nodes) {
                    sel.add(n.toBytes());
                }
                var out = new java.io.ByteArrayOutputStream();
                io.github.search5.hg4j.internal.exchange.BundleMaker.writeChangegroup01(layout, sel, node -> 0, out, false);
                assertThat(out.size()).as(d.name() + " 기본").isGreaterThan(0);
                assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> io.github.search5.hg4j.internal.exchange.BundleMaker
                        .writeChangegroup01(layout, sel, node -> 0, new java.io.ByteArrayOutputStream(), true)))
                        .as(d.name() + " 엄격").isNotNull();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /** In strict mode verify also counts damage found in its own revlog's node lookups as an error and does not stop midway. */
    @Test
    void 엄격_모드의_verify_는_끝까지_돌아_손상을_오류로_보고한다() throws Exception {
        for (Damage d : new Damage[] {Damage.ROOT_FF, Damage.ZEROS}) {
            Path work = SafeFiles.newTempDir("sn");
            try {
                Path dir = work.resolve("r");
                build(dir);
                damage(dir, d);
                try (Hg hg = Hg.open(dir, options(true))) {
                    var r = hg.verify().call();
                    assertThat(r.errorCount()).as(d.name() + " 같은 손상은 한 번만 센다 " + r.problems()).isEqualTo(1);
                    assertThat(r.changesets()).as(d.name()).isEqualTo(15);
                    assertThat(r.problems()).as(d.name()).anyMatch(p -> p.description().contains("persistent nodemap"));
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
