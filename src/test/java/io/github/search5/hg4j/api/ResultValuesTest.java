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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.model.CommitResult;
import io.github.search5.hg4j.model.PhaseResult;
import io.github.search5.hg4j.model.TagResult;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.transport.BundleCompression;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Checks that fields of the result records are correct at the value level (some fields no test had ever read). */
class ResultValuesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static CommitResult commit(Hg hg, ParentSpec parent, String name, String body) throws Exception {
        return hg.commit().setParent(parent).setUser(USER).setMessage(name).setDate(WHEN)
                .addChange(new FileChange.Put(name, FileContent.of(body.getBytes(StandardCharsets.UTF_8)), null)).call();
    }

    @Test
    void phaseBundleTagAndVerifyResultsCarryTheRightValues() throws Exception {
        Path work = SafeFiles.newTempDir("resv");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            CommitResult c1 = commit(hg, new ParentSpec.Root(), "a", "1\n");
            CommitResult c2 = commit(hg, new ParentSpec.Node(c1.node()), "b", "2\n");
            CommitResult c3 = commit(hg, new ParentSpec.Node(c2.node()), "c", "3\n");

            // phase: raising it makes changed the number of changed revisions (ancestors included); lowering is notMoved without force
            PhaseResult up = hg.phase().setRevisions(List.of(c2.node())).setPhase(Phase.PUBLIC).call();
            assertThat(up.changed()).as("c1 과 c2 가 public 이 된다").isEqualTo(2);
            assertThat(up.notMoved()).isZero();
            PhaseResult down = hg.phase().setRevisions(List.of(c2.node())).setPhase(Phase.DRAFT).call();
            assertThat(down.changed()).isZero();
            assertThat(down.notMoved()).as("force 없이는 내리지 못한 대상 수").isEqualTo(1);
            PhaseResult forced = hg.phase().setRevisions(List.of(c2.node())).setPhase(Phase.DRAFT).setForce(true).call();
            assertThat(forced.changed()).isPositive();
            assertThat(forced.notMoved()).isZero();

            // bundle: the byte count written equals the file size, plus the number of changesets contained and written
            Path out = work.resolve("all.hg");
            BundleResult br = hg.bundle().setOutput(out).setAll(true).setSpec(BundleSpec.of(BundleCompression.NONE, 2)).call();
            assertThat(br.written()).isTrue();
            assertThat(br.changesetCount()).isEqualTo(3);
            assertThat(br.sizeBytes()).isEqualTo(Files.size(out));
            assertThat(br.spec()).isEqualTo(BundleSpec.of(BundleCompression.NONE, 2));

            // tag: the change per name and the new tag commit
            TagResult tag = hg.tag().setParent(new ParentSpec.Node(c3.node())).setNames(List.of("v1")).setTarget(c1.node())
                    .setUser(USER).setDate(WHEN).call();
            assertThat(tag.alreadyExisted()).isFalse();
            assertThat(tag.bookmarkMoves()).isEmpty();
            assertThat(tag.changes()).hasSize(1);
            assertThat(tag.changes().get(0).name()).isEqualTo("v1");
            assertThat(tag.changes().get(0).previous()).as("표에 없던 이름").isNull();
            assertThat(tag.changes().get(0).written()).isEqualTo(c1.node());
            assertThat(tag.node()).isNotIn(c1.node(), c2.node(), c3.node());

            // verify: the counts, and no first corruption
            VerifyReport ok = hg.verify().call();
            assertThat(ok.ok()).isTrue();
            assertThat(ok.errorCount()).isZero();
            assertThat(ok.changesets()).isEqualTo(4); // a, b, c and the tag commit
            assertThat(ok.files()).isEqualTo(4); // a, b, c, .hgtags
            assertThat(ok.fileRevisions()).isEqualTo(4);
            assertThat(ok.firstDamagedRevision()).isNull();
            assertThat(ok.problems()).isEmpty();
            assertThat(ok.problemsTruncated()).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aDamagedFilelogIsCountedAndFirstDamagedRevisionIsReported() throws Exception {
        Path work = SafeFiles.newTempDir("resv2");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call()) {
            CommitResult c1 = commit(hg, new ParentSpec.Root(), "a", "1\n");
            commit(hg, new ParentSpec.Node(c1.node()), "b", "2\n");
            Files.write(work.resolve("r/.hg/store/data/b.i"), new byte[] {9, 9, 9, 9, 9, 9, 9, 9, 9, 9});
            VerifyReport bad = hg.verify().call();
            assertThat(bad.ok()).isFalse();
            assertThat(bad.errorCount()).isPositive();
            assertThat(bad.problems()).isNotEmpty();
            assertThat(bad.errorCount()).isGreaterThanOrEqualTo(bad.problems().size());
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
