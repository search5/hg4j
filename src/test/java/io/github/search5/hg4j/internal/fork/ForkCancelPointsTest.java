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
package io.github.search5.hg4j.internal.fork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.ObjectFetch;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The object-list scan and the marker copy of a fork also honour cancellation (S08 R-99b). */
class ForkCancelPointsTest {
    @Test
    void theObjectScanAndTheMarkerCopyStopWhenCancelled() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("fcp-");
        try {
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\nusercache = " + work.resolve("uc") + "\n");
            for (int i = 0; i < 3; i++) {
                Files.writeString(src.resolve("f" + i), "content " + i + "\n");
                assertThat(TestHg.run(src, "ci", "-qAm", "c" + i, "-d", i + " 0").rc()).isZero();
            }
            assertThat(TestHg.run(src, "--config", "experimental.evolution=true", "debugobsolete", "1".repeat(40), TestHg.run(src, "log", "-r", "0", "-T", "{node}").out()).rc()).isZero();
            var repo = OpenRepo.open(src, io.github.search5.hg4j.HgEnvironment.builder().build());
            try {
                RepoState st = RepoState.of(repo);
                AtomicInteger asked = new AtomicInteger();
                assertThatThrownBy(() -> ObjectFetch.scan(st, new int[] {0, 1, 2}, () -> asked.incrementAndGet() > 1))
                        .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
                assertThat(asked.get()).isEqualTo(2);

                RepoLayout to = RepoLayout.open(src);
                Path dstRepo = work.resolve("dst");
                assertThat(TestHg.run(work, "init", dstRepo.toString()).rc()).isZero();
                assertThatThrownBy(() -> Forker.copyRelevantMarkers(to, RepoLayout.open(dstRepo), st.revlog(), new int[] {0}, new byte[] {1}, () -> true))
                        .isInstanceOfSatisfying(TxnException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CANCELLED));
            } finally {
                repo.close();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
