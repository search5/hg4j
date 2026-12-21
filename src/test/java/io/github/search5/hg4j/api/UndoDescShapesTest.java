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
import io.github.search5.hg4j.model.RollbackResult;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * S02 7.2 A-65, A-76 / R3-10: rollback when {@code undo.desc} is corrupt. Observed on real hg 7.2: with a single line, an empty file,
 * a first line that is not a number, or a negative number, hg dies with an exception and leaves the repository unchanged; when enough
 * lines are present (even if the second line is empty, there are lines after the third, or the name is not UTF-8) it rolls back; and
 * if the number on the first line is larger than the real value, the tip after the rollback is taken from the real changelog (hg was
 * observed to report the number in the text minus 1). This library never dies with an exception and always applies the undo (the undo
 * itself is intact), and reports only the name as an unknown value (empty text); the reported tip is always taken from the real
 * changelog.
 */
class UndoDescShapesTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static NodeId put(Hg hg, ParentSpec p, String name) throws Exception {
        return hg.commit().setParent(p).setUser(USER).setMessage(name).setDate(WHEN)
                .addChange(new FileChange.Put(name + ".txt", FileContent.of((name + "\n").getBytes(StandardCharsets.UTF_8)), null))
                .call().node();
    }

    @ParameterizedTest
    @ValueSource(strings = {"x\n", "", "1\n", "abc\ncommit\n", "-5\ncommit\n", "1\n\n", "999\ncommit\n", "1\ncommit\nextra1\nextra2\n"})
    void rollbackAlwaysAppliesTheUndoAndReportsTheRealTip(String desc) throws Exception {
        Path root = SafeFiles.newTempDir("udesc");
        try (Hg hg = Hg.init().setDirectory(root.resolve("r")).setOptions(options()).call()) {
            NodeId a = put(hg, new ParentSpec.Root(), "a");
            put(hg, new ParentSpec.Node(a), "b");
            Files.writeString(root.resolve("r/.hg/undo.desc"), desc, StandardCharsets.ISO_8859_1);
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.tipAfter()).as("알리는 tip 은 되돌린 뒤 실제 changelog").isEqualTo(a);
            assertThat(r.removedChangesets()).isEqualTo(1);
            assertThat(hg.tip().call()).isEqualTo(a);
            assertThat(root.resolve("r/.hg/undo.desc")).doesNotExist();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @org.junit.jupiter.api.Test
    void aMissingDescNamesNoTransactionAndStillRollsBack() throws Exception {
        Path root = SafeFiles.newTempDir("udesc");
        try (Hg hg = Hg.init().setDirectory(root.resolve("r")).setOptions(options()).call()) {
            NodeId a = put(hg, new ParentSpec.Root(), "a");
            put(hg, new ParentSpec.Node(a), "b");
            Files.delete(root.resolve("r/.hg/undo.desc"));
            RollbackResult r = hg.rollback().call();
            assertThat(r.applied()).isTrue();
            assertThat(r.transactionName()).isEmpty();
            assertThat(hg.tip().call()).isEqualTo(a);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
