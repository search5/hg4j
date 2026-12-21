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
 * 손상된 persistent nodemap 의 두 모드(S01 F-74, 00 3.4)와 verify 의 보고(S15 V-8b). 정답이 없는 구현 시험이다. 기본은 손상을 무시하고
 * 색인으로 답하고, 엄격 모드는 trie 가 어긋난 손상(뿌리 블록의 앞 12바이트를 0xff, 전체를 0)에서 {@code CORRUPT} 로 끝나며 도킷 쓰레기와 데이터 파일
 * 삭제에서는 정상이다.
 */
class StrictNodemapTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");

    private static OpenOptions options(boolean strict) {
        return OpenOptions.defaults().environment(HgEnvironment.builder().strictNodemap(strict)
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** 개정 15개의 nodemap 저장소를 만들고 node 목록을 돌려준다. */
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

    /** 도킷이 가리키는 데이터 파일(옛 uid 의 파일이 남아 있을 수 있다). */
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
                Arrays.fill(b, b.length - 64, b.length - 52, (byte) 0xff); // 뿌리 블록(마지막)의 앞 12바이트
                Files.write(nd, b);
            }
            case ZEROS -> Files.write(nd, new byte[(int) Files.size(nd)]);
            case DOCKET_GARBAGE -> Files.write(dir.resolve(".hg/store/00changelog.n"), "garbage garbage garbage garbage garbage"
                    .getBytes(StandardCharsets.US_ASCII));
            case DATA_DELETED -> Files.delete(nd);
        }
    }

    /** 모든 node 를 풀어 본다. 반환: 오류 종류 목록(성공은 null 이 아닌 빈 칸 없이 생략), 틀린 답은 AssertionError. */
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
                // 저장소는 그대로: 기본 모드는 여전히 읽는다
                assertThat(lookups(dir, nodes, false)).as(d.name() + " 기본 모드").isEmpty();
                // verify 는 읽기가 중단되는 손상을 오류로 보고한다(S15 V-8b: 엄격 모드에서 읽기가 중단되는 손상은 오류로 센다)
                try (Hg hg = Hg.open(dir, options(true))) {
                    assertThat(hg.verify().call().errorCount()).as(d.name() + " verify 오류").isGreaterThan(0);
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }

    /**
     * 엄격 모드에서 읽기가 중단되는 손상(trie 어긋남)을 verify 가 어떻게 세는가의 관찰을 고정한다.
     * 오류로 센다(경고 줄은 따로 붙지 않는다). 실제 hg 7.2 Python 판은 이 손상을 verify 에서 아무것도 보고하지 않고, Rust 7.2.4 판은
     * {@code abort: 00changelog@<node>: no node} 로 verify 를 중단한다(2026-12-05 관찰) — 엄격 모드는 Rust 판 방향의 오류다.
     * 기본 모드에서는 같은 손상이 경고로만 센다.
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

    /** 트랜잭션 안의 쓰기 경로(StoreWriter 가 여는 revlog)에도 엄격 모드가 걸린다. */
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

    /** 공개 API 의 커밋은 엄격 모드에서 손상된 trie 를 만나면 CORRUPT 로 끝나고 저장소를 바꾸지 않는다. */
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

    /** 서버가 serving 하는 번들 만들기 길(BundleMaker)에도 엄격 모드가 걸린다(남은 것). */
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

    /** 엄격 모드의 verify 는 자기 revlog 의 node 찾기에서도 손상을 오류로 세고 도중에 끝나지 않는다. */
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
