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
 * S11 H-8b: 복사 원본을 따라가는 단계가 옛 상한(100,000)을 넘는 이름 바꾸기 사슬(선형 이력 105,000 개정, 100 개정마다 이름
 * 바꾸기, 1049번)에서 {@code status -C --rev 0 --rev tip} 이 hg 와 같이 끝까지 따라간 원본을 보고한다. 정답은 실제 hg 의 같은 질의
 * ({@link HgRecording}; {@code HG4J_HG_CHECK=1} 이면 실제 hg 와 확인). 저장소는 실제 hg 로 init 한 뒤 TraceChainStore 가 StoreWriter 로 개정 로그를 직접 써서 만든다(3~4분).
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
