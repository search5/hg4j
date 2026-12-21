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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S15 V-9: {@code verify} polls for cancellation even while checking a single file with a very large number of revisions. With one
 * file, the per-file cancellation check runs only once, so reporting cancellation at the second poll after the file phase begins
 * only stops an implementation that also polls inside the revision loop (every 1024 revisions); any other implementation would run
 * to completion.
 */
class VerifyOneFileCancelTest {
    @Test
    void aSingleFileWithManyRevisionsIsCancelledInsideItsRevisionLoop() throws Exception {
        Path dir = SafeFiles.newTempDir("vcancel-");
        try {
            Hg.init().setDirectory(dir.resolve("r")).call().close();
            try (Hg hg = Hg.open(dir.resolve("r"))) {
                io.github.search5.hg4j.NodeId tip = null;
                for (int i = 0; i < 1100; i++) {
                    tip = hg.commit().setParent(tip == null ? new ParentSpec.Root() : new ParentSpec.Node(tip))
                            .setUser(new HgUser("a <a@b>")).setMessage("c" + i).setDate(Instant.EPOCH.atOffset(ZoneOffset.UTC))
                            .addChange(new FileChange.Put("f", FileContent.of(("v" + i + "\n").getBytes()), null)).call().node();
                }
                AtomicInteger afterFiles = new AtomicInteger(-1);
                HgProgressMonitor m = new HgProgressMonitor() {
                    @Override
                    public void beginTask(String title, long totalWork) {
                        if (title.toLowerCase(java.util.Locale.ROOT).contains("file")) {
                            afterFiles.set(0);
                        }
                    }

                    @Override
                    public boolean isCancelled() {
                        return afterFiles.get() >= 0 && afterFiles.incrementAndGet() >= 2;
                    }
                };
                assertThatThrownBy(() -> hg.verify().setLockless(true).setProgressMonitor(m).call())
                        .isInstanceOf(HgCancelledException.class);
                assertThat(afterFiles.get()).as("파일 단계가 시작되었다").isGreaterThanOrEqualTo(2);
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
