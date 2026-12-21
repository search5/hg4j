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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.FileStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.HgRecording;
import vectors.SafeFiles;

/**
 * S11 H-8b: on a rename chain where tracing the copy source goes past the former limit of 100,000 steps (linear history of 105,000
 * revisions, a rename every 100 revisions, case 1049), {@code status -C --rev 0 --rev tip} reports the source it followed all the way
 * back, as hg does. The expected answer is the same query on real hg ({@link HgRecording}; with {@code HG4J_HG_CHECK=1} it is checked
 * against real hg). The repository is initialized with real hg and then filled in by TraceChainStore, which writes the revision log
 * directly through StoreWriter (3 to 4 minutes).
 */
@Tag("slow")
class TraceChainBeyondOldLimitHgTest {
    private static final int N = 105_000;
    private static final int EVERY = 100;

    @Test
    @Order(1)
    void aChainLongerThanTheOldStepLimitReportsTheOriginLikeHg() throws Exception {
        assumeTrue(TestHg.available());
        Path root = SafeFiles.newTempDir("tchainbig");
        try {
            Path repo = TraceChainRepo.build(root, N, EVERY);
            HgRecording rec = HgRecording.open("trace-chain-beyond-limit", "/usr/bin/hg");
            String script = "chain n=" + N + " every=" + EVERY + "; hg status -C --rev 0 --rev tip";
            Map<String, Object> want = rec.obtain("chain-105k", script, () -> {
                TestHg.Out o = TestHg.run(repo, "status", "-C", "--rev", "0", "--rev", "tip");
                assertThat(o.rc()).isZero();
                return Map.of("status", o.out());
            });
            TreeSet<String> hgSays = new TreeSet<>(List.of(((String) want.get("status")).split("\n")));
            TreeSet<String> ours = new TreeSet<>();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(TraceChainRepo.env()));
                    HgCursor<FileStatus> c = hg.status().setFrom(new RevisionSelector.Rev(0)).setTo(new RevisionSelector.Tip()).call()) {
                for (FileStatus f : c) {
                    char k = f.status().name().charAt(0);
                    ours.add(k + " " + f.path());
                    if (f.copySource() != null) {
                        ours.add("  " + f.copySource());
                    }
                }
            }
            assertThat(ours).isEqualTo(hgSays);
            assertThat(ours).contains("  " + TraceChainRepo.name(0));
            assertThat(rec.mismatches()).isEmpty();
            rec.flush(false);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
