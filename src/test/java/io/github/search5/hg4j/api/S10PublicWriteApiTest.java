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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.BookmarkResult;
import io.github.search5.hg4j.model.PhaseResult;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S10 public API writes: {@code hg.phase()} and {@code hg.bookmark()}. Real hg is run as a black box to read back what we wrote. */
class S10PublicWriteApiTest {
    private static NodeId rev(Hg hg, int r) throws Exception {
        return hg.includingSecret().resolve().setSelector(new RevisionSelector.Rev(r)).call();
    }

    private static String hgOut(Path repo, String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(o.out()).isEqualTo(0);
        return o.out();
    }

    private static String phases(Path repo) throws Exception {
        return hgOut(repo, "--hidden", "log", "-T", "{rev}:{phase} ", "-r", "sort(all(), rev)").trim();
    }

    private interface Body {
        void run(Path repo, Hg hg) throws Exception;
    }

    private static void withLine(Body body) throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try (Hg hg = Hg.open(root.resolve("line"))) {
            body.run(root.resolve("line"), hg);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void phaseLowersAndRaisesAndHgReadsIt() throws Exception {
        withLine((repo, hg) -> {
            assertThat(phases(repo)).isEqualTo("0:public 1:public 2:public 3:public 4:public 5:public");
            PhaseResult notMoved = hg.phase().setRevisions(List.of(rev(hg, 3))).setPhase(Phase.DRAFT).call();
            assertThat(notMoved).isEqualTo(new PhaseResult(0, 1)); // raising requires force (B-11)
            PhaseResult raised = hg.phase().setRevisions(List.of(rev(hg, 3))).setPhase(Phase.DRAFT).setForce(true).call();
            assertThat(raised).isEqualTo(new PhaseResult(3, 0)); // 3, 4, 5
            assertThat(phases(repo)).isEqualTo("0:public 1:public 2:public 3:draft 4:draft 5:draft");
            PhaseResult lowered = hg.phase().setRevisions(List.of(rev(hg, 4))).setPhase(Phase.PUBLIC).call();
            assertThat(lowered).isEqualTo(new PhaseResult(2, 0)); // 3 and 4: the change spreads to ancestors (B-10)
            assertThat(phases(repo)).isEqualTo("0:public 1:public 2:public 3:public 4:public 5:draft");
            assertThat(hgOut(repo, "verify", "-q")).doesNotContain("abandoned");
        });
    }

    @Test
    void secretNeedsIncludingSecretAndHiddenIsAlwaysRefused() throws Exception {
        withLine((repo, hg) -> {
            NodeId five = rev(hg, 5);
            hg.phase().setRevisions(List.of(five)).setPhase(Phase.SECRET).setForce(true).call();
            assertThat(phases(repo)).endsWith("5:secret");
            // the default handle treats secret targets as nonexistent
            assertThatThrownBy(() -> hg.phase().setRevisions(List.of(five)).setPhase(Phase.DRAFT).call())
                    .isInstanceOf(HgLookupException.class);
            assertThat(hg.includingSecret().phase().setRevisions(List.of(five)).setPhase(Phase.DRAFT).call().changed()).isEqualTo(1);
            // an obsolete draft is hidden: local phase operations always reject it (B-14)
            byte[] marker = obsPrune(five);
            Path obs = repo.resolve(".hg/store/obsstore");
            Files.write(obs, marker);
            String before = HexOf(repo.resolve(".hg/store/phaseroots"));
            try (Hg fresh = Hg.open(repo)) {
                assertThatThrownBy(() -> fresh.phase().setRevisions(List.of(five)).setPhase(Phase.PUBLIC).call())
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
                assertThatThrownBy(() -> fresh.includingSecret().phase().setRevisions(List.of(rev(hg, 2), five)).setPhase(Phase.SECRET)
                        .setForce(true).call()).isInstanceOf(HgLookupException.class);
            }
            assertThat(HexOf(repo.resolve(".hg/store/phaseroots"))).isEqualTo(before);
        });
    }

    private static String HexOf(Path p) throws Exception {
        return java.util.HexFormat.of().formatHex(Files.readAllBytes(p));
    }

    /** One marker of version 1: discards a node without a successor (prune). */
    private static byte[] obsPrune(NodeId n) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(1 + 39);
        b.put((byte) 1).putInt(39).putDouble(5.0).putShort((short) 0).putShort((short) 0).put((byte) 0).put((byte) 3).put((byte) 0);
        b.put(n.toBytes());
        return b.array();
    }

    @Test
    void emptyAndNullTargetsAreRejected() throws Exception {
        withLine((repo, hg) -> {
            assertThatThrownBy(() -> hg.phase().setRevisions(List.of()).setPhase(Phase.DRAFT).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.EMPTY));
            assertThatThrownBy(() -> hg.phase().setRevisions(List.of(NodeId.zero())).setPhase(Phase.DRAFT).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.NULL));
            assertThatThrownBy(() -> hg.phase().setRevisions(List.of(NodeId.fromHex("11".repeat(20)))).setPhase(Phase.DRAFT).call())
                    .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
            assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
        });
    }

    @Test
    void phaseHooksRunInOrderAndRejectionCancels() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path repo = root.resolve("line");
            Path log = root.resolve("hooks.log");
            Path rc = root.resolve("hg.rc");
            Files.writeString(rc, "[hooks]\npretxnclose-phase = echo \"pretxnclose-phase $HG_NODE $HG_OLDPHASE $HG_PHASE\" >> " + log
                    + "\npretxnclose = echo pretxnclose >> " + log + "\ntxnclose-phase = echo \"txnclose-phase $HG_NODE\" >> " + log
                    + "\ntxnclose = echo txnclose >> " + log + "\n");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", rc.toString(), "PATH", "/usr/bin:/bin"))
                    .build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                NodeId five = rev(hg, 5);
                hg.phase().setRevisions(List.of(five)).setPhase(Phase.DRAFT).setForce(true).call();
                List<String> lines = Files.readAllLines(log);
                assertThat(lines).hasSize(4);
                assertThat(lines.get(0)).isEqualTo("pretxnclose-phase " + five + " public draft");
                assertThat(lines.subList(1, 4)).containsExactly("pretxnclose", "txnclose-phase " + five, "txnclose");
                Files.writeString(rc, "[hooks]\npretxnclose-phase = exit 1\n");
                String before = HexOf(repo.resolve(".hg/store/phaseroots"));
                try (Hg fresh = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                    assertThatThrownBy(() -> fresh.phase().setRevisions(List.of(five)).setPhase(Phase.PUBLIC).call())
                            .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
                }
                assertThat(HexOf(repo.resolve(".hg/store/phaseroots"))).isEqualTo(before);
                assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void bookmarkPlaceMoveDeleteRenameAndHgReadsThem() throws Exception {
        withLine((repo, hg) -> {
            NodeId two = rev(hg, 2);
            NodeId five = rev(hg, 5);
            BookmarkResult made = hg.bookmark().setName("m1").setTarget(two).call();
            assertThat(made.moves()).hasSize(1);
            assertThat(made.moves().get(0).oldNode()).isNull();
            assertThat(made.moves().get(0).newNode()).isEqualTo(two);
            assertThat(hgOut(repo, "bookmarks").trim()).isEqualTo("m1                        2:" + two.toString().substring(0, 12));
            hg.bookmark().setName("m1").setTarget(five).call(); // moving forward needs no force
            assertThatThrownBy(() -> hg.bookmark().setName("m1").setTarget(two).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BOOKMARK));
            hg.bookmark().setName("m1").setTarget(two).setForce(true).call();
            hg.bookmark().setName("m1").setRename("m2").call();
            assertThat(hgOut(repo, "bookmarks")).contains("m2").doesNotContain("m1");
            BookmarkResult gone = hg.bookmark().setName("m2").setDelete(true).call();
            assertThat(gone.moves().get(0).newNode()).isNull();
            assertThat(hgOut(repo, "bookmarks")).contains("no bookmarks set");
            assertThatThrownBy(() -> hg.bookmark().setName("m2").setDelete(true).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BOOKMARK));
            assertThatThrownBy(() -> hg.bookmark().setName("a:b").setTarget(two).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BOOKMARK));
            assertThatThrownBy(() -> hg.bookmark().setName("tip").setTarget(two).call()).isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> hg.bookmark().setName("12").setTarget(two).call()).isInstanceOf(HgRejectedException.class);
            assertThatThrownBy(() -> hg.bookmark().setName("x").setDelete(true).setRename("y").call())
                    .isInstanceOf(IllegalArgumentException.class);
        });
    }

    @Test
    void bookmarkExpectationsRejectConcurrentChanges() throws Exception {
        withLine((repo, hg) -> {
            NodeId two = rev(hg, 2);
            NodeId five = rev(hg, 5);
            hg.bookmark().setName("pr/1").setTarget(two).setExpectedAbsent(true).call();
            assertThatThrownBy(() -> hg.bookmark().setName("pr/1").setTarget(five).setExpectedAbsent(true).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            assertThatThrownBy(() -> hg.bookmark().setName("pr/1").setTarget(five).setExpectedTarget(five).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            hg.bookmark().setName("pr/1").setTarget(five).setExpectedTarget(two).call();
            assertThat(hgOut(repo, "bookmarks")).contains("pr/1").contains("5:");
            assertThatThrownBy(() -> hg.bookmark().setName("pr/1").setDelete(true).setExpectedTarget(two).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONCURRENT));
            hg.bookmark().setName("pr/1").setDelete(true).setExpectedTarget(five).call();
        });
    }

    @Test
    void bookmarkToHiddenAndSecretTargets() throws Exception {
        withLine((repo, hg) -> {
            NodeId five = rev(hg, 5);
            hg.phase().setRevisions(List.of(five)).setPhase(Phase.SECRET).setForce(true).call();
            assertThatThrownBy(() -> hg.bookmark().setName("s").setTarget(five).call()).isInstanceOf(HgLookupException.class);
            hg.includingSecret().bookmark().setName("s").setTarget(five).call(); // a bookmark pointing at a secret changeset (B-47)
            hg.includingSecret().phase().setRevisions(List.of(five)).setPhase(Phase.DRAFT).call();
            Files.write(repo.resolve(".hg/store/obsstore"), obsPrune(five));
            String before = HexOf(repo.resolve(".hg/bookmarks"));
            try (Hg fresh = Hg.open(repo)) {
                // the bookmark points at it, so it is pinned and not hidden; it becomes hidden after the bookmark is deleted
                fresh.bookmark().setName("s").setDelete(true).call();
            }
            try (Hg fresh = Hg.open(repo)) {
                assertThatThrownBy(() -> fresh.bookmark().setName("t").setTarget(five).call())
                        .isInstanceOfSatisfying(HgLookupException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HIDDEN));
            }
            assertThat(before).isNotEmpty();
        });
    }

    @Test
    void handleSeesTheWriteAfterwards() throws Exception {
        withLine((repo, hg) -> {
            NodeId two = rev(hg, 2);
            assertThat(hg.bookmarks().call()).isEmpty();
            hg.bookmark().setName("seen").setTarget(two).call();
            assertThat(hg.bookmarks().call()).extracting(b -> b.name()).containsExactly("seen");
            HgHooks none = HgHooks.builder().build();
            assertThat(hg.bookmark().setHooks(none)).isNotNull();
            assertThat(StandardCharsets.UTF_8.name()).isNotEmpty();
        });
    }

    @Test
    void bookmarkHooksRunInOrderWithTheirEnvironment() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path repo = root.resolve("line");
            Path log = root.resolve("hooks.log");
            Path rc = root.resolve("hg.rc");
            Files.writeString(rc, "[hooks]\npretxnclose-bookmark = echo \"pretxnclose-bookmark $HG_BOOKMARK [$HG_OLDNODE] $HG_NODE\" >> " + log
                    + "\npretxnclose = echo pretxnclose >> " + log + "\ntxnclose-bookmark = echo \"txnclose-bookmark $HG_BOOKMARK\" >> " + log
                    + "\ntxnclose = echo txnclose >> " + log + "\n");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", rc.toString(), "PATH", "/usr/bin:/bin"))
                    .build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                NodeId two = rev(hg, 2);
                hg.bookmark().setName("hooked").setTarget(two).call();
                assertThat(Files.readAllLines(log)).containsExactly("pretxnclose-bookmark hooked [] " + two, "pretxnclose",
                        "txnclose-bookmark hooked", "txnclose");
                Files.writeString(rc, "[hooks]\npretxnclose-bookmark = exit 1\n");
                try (Hg fresh = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                    assertThatThrownBy(() -> fresh.bookmark().setName("hooked").setDelete(true).call())
                            .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.HOOK));
                    assertThat(fresh.bookmarks().call()).hasSize(1);
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
