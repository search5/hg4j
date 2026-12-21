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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * S02 A-72, A-73: even when one request changes several changesets plus bookmarks, phases, markers and fncache together, it is a single transaction,
 * and one rollback (by the library or by real {@code hg rollback -f}) restores the files to their state before the request.
 */
class GapSingleTransactionTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    /** A long name that also reaches the hashed-name path of fncache. */
    private static final String LONG = "Deep.Dir/" + "VeryLongName_".repeat(12) + ".txt";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build());
    }

    private static NodeId put(Hg hg, ParentSpec parent, String path, String text) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(text).setDate(WHEN)
                .addChange(new FileChange.Put(path, FileContent.of((text + "\n").getBytes(StandardCharsets.UTF_8)), null)).call().node();
    }

    @ParameterizedTest
    @ValueSource(strings = {"graft-many-landing", "merge-landing-publish", "squash-landing-secret", "pull-everything"})
    void 여러_가지를_한꺼번에_바꾼_요청은_rollback_한_번으로_모두_되돌아간다(String op) throws Exception {
        Path root = SafeFiles.newTempDir("gap-txn");
        try {
            Path repo = root.resolve("r");
            Path other = root.resolve("o");
            NodeId a;
            NodeId b;
            NodeId c1;
            NodeId c2;
            NodeId c3;
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
                a = put(hg, new ParentSpec.Root(), "a.txt", "a");
                b = put(hg, new ParentSpec.Node(a), "b.txt", "b");
                c1 = put(hg, new ParentSpec.Node(a), LONG, "c1");
                c2 = put(hg, new ParentSpec.Node(c1), "n1/x.txt", "c2");
                c3 = put(hg, new ParentSpec.Node(c2), "n2/y.txt", "c3");
                hg.bookmark().setName("m").setTarget(b).call();
            }
            Files.writeString(repo.resolve(".hg/hgrc"), "[experimental]\nevolution=all\n[phases]\npublish=false\n");
            if (op.equals("pull-everything")) {
                // a copy with the same root: one pull receives a new changeset, two bookmarks, a public promotion and obsolete markers
                OperationRollbackTest.copyTree(repo, other);
                try (Hg hg = Hg.open(other, options())) {
                    NodeId d = put(hg, new ParentSpec.Node(b), LONG + ".2", "d");
                    NodeId e = put(hg, new ParentSpec.Node(d), "n3/z.txt", "e");
                    hg.bookmark().setName("ob").setTarget(e).call();
                    hg.bookmark().setName("m").setTarget(e).setForce(true).call();
                    hg.phase().setRevisions(List.of(b)).setPhase(Phase.PUBLIC).call();
                }
                if (TestHg.available()) {
                    var out = TestHg.run(other, "debugobsolete", "0123456789012345678901234567890123456789", c3.toHex(),
                            "-d", "1700000000 0", "--config", "experimental.evolution=all");
                    assertThat(out.rc()).as(out.out()).isZero();
                }
            }
            Map<String, String> before = OperationRollbackTest.state(repo);
            try (Hg hg = Hg.open(repo, options())) {
                var landing = new Landing("m", new BookmarkExpectation.At(b), op.equals("merge-landing-publish"),
                        op.equals("squash-landing-secret") ? Phase.SECRET : null);
                switch (op) {
                    case "graft-many-landing" -> hg.graft().setDestination(b).setSources(List.of(c1, c2, c3)).setUser(USER)
                            .setDate(WHEN).setLanding(landing).call();
                    case "merge-landing-publish" -> hg.merge().setP1(b).setP2(c3).setUser(USER).setMessage("merge").setDate(WHEN)
                            .setLanding(landing).call();
                    case "squash-landing-secret" -> hg.squash().setP1(b).setP2(c3).setUser(USER).setMessage("squash").setDate(WHEN)
                            .setLanding(landing).call();
                    default -> hg.pull().setSource(other.toString()).call();
                }
            }
            Map<String, String> after = OperationRollbackTest.state(repo);
            assertThat(after).isNotEqualTo(before);
            if (!op.equals("pull-everything")) {
                assertThat(after.get("bookmarks")).as("bookmark 이동").isNotEqualTo(before.get("bookmarks"));
            }
            Path copy = root.resolve("copy");
            OperationRollbackTest.copyTree(repo, copy);
            try (Hg hg = Hg.open(repo, options())) {
                assertThat(hg.rollback().call().applied()).isTrue();
            }
            assertThat(OperationRollbackTest.state(repo)).as("라이브러리 rollback").isEqualTo(before);
            if (TestHg.available()) {
                var out = TestHg.run(copy, "rollback", "-f");
                assertThat(out.rc()).as(out.out()).isZero();
                assertThat(OperationRollbackTest.state(copy)).as("실제 hg rollback").isEqualTo(before);
                assertThat(TestHg.run(copy, "verify", "-q").rc()).isZero();
                assertThat(TestHg.run(repo, "verify", "-q").rc()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
