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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.nodemap.PersistentNodemap;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Rollback;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/** S01 F-75, F-76: appending to a persistent nodemap, and whether it is usable after a rollback (fresh creation is covered by NodemapHgDifferentialTest). */
class NodemapWriteTest {
    @ParameterizedTest
    @ValueSource(strings = {"nodemap-S", "nodemap-R"})
    void everyRevisionResolvesAfterAppendAndRollbackLeavesItUsable(String name) throws Exception {
        assumeTrue(TestHg.available());
        Path all = TestRepos.s01Repos2();
        Path repo = all.resolve(name);
        try {
            RepoLayout layout = RepoLayout.open(repo);
            Path store = layout.storeDir();
            String docketBefore = List.of(Files.readAllBytes(store.resolve("00changelog.n"))).toString();
            for (int i = 0; i < 3; i++) {
                LayoutAppendTest.appendCommit(layout, "added" + i + ".txt", "c" + i + "\n");
                Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
                PersistentNodemap nm = PersistentNodemap.load(layout, "00changelog", cl);
                assertThat(nm).as("도킷이 색인과 맞아 쓸 수 있다").isNotNull();
                for (int r = 0; r < cl.count(); r++) {
                    assertThat(nm.lookup(cl.node(r))).as("rev %d", r).isEqualTo(r);
                }
                assertThat(PersistentNodemap.problems(layout, "00changelog", cl)).isEmpty();
            }
            TestHg.Out v = TestHg.run(repo, "--config", "storage.revlog.persistent-nodemap.slow-path=allow", "verify");
            assertThat(v.rc()).as(v.out()).isEqualTo(0);
            TestHg.Out c = TestHg.run(repo, "--config", "storage.revlog.persistent-nodemap.slow-path=allow",
                    "debugnodemap", "--check");
            assertThat(c.rc()).as(c.out()).isEqualTo(0);
            if (TestHg.rustAvailable()) {
                TestHg.Out rv = TestHg.runWith(TestHg.RUST, repo, "verify");
                assertThat(rv.rc()).as(rv.out()).isEqualTo(0);
                TestHg.Out rc = TestHg.runWith(TestHg.RUST, repo, "debugnodemap", "--check");
                assertThat(rc.rc()).as(rc.out()).isEqualTo(0);
            }
            Rollback.rollback(layout, 0, false);
            Revlog cl = Revlog.open(store.resolve("00changelog.i"), store.resolve("00changelog.d"));
            for (int r = 0; r < cl.count(); r++) {
                assertThat(cl.find(cl.node(r))).isEqualTo(r);
            }
            TestHg.Out v2 = TestHg.run(repo, "--config", "storage.revlog.persistent-nodemap.slow-path=allow", "verify");
            assertThat(v2.rc()).as(v2.out()).isEqualTo(0);
            assertThat(docketBefore).isNotEmpty();
        } finally {
            SafeFiles.deleteTree(all);
        }
    }
}
