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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * {@code lfs.threshold} 의 값 문법과 뜻(S09 2절, R3b3-04)을 실제 hg(블랙박스)의 {@code hg commit} 과 견준다. 관찰: 0 은 "기준
 * 없음", 기준보다 <b>커야</b> LFS, 소수와 빈 값과 숫자 아님은 설정 오류로 커밋 실패, 음수도 실패, 단위 접미(KB 등)는 받는다.
 */
class LfsThresholdHgTest {
    private static final String[] VALUES = {"abc", "-1", "0", "10", "10MB", "10 B", "1.5", "5 b", "1k", "1 kb", "9223372036854775807",
        "9223372036854775808", "99999999999999999999", "", " 6 ", "+10", "010", "1e1"};
    private static final int[] SIZES = {0, 5, 30};

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        tmp = SafeFiles.newTempDir("s09-threshold-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    /** hg 가 LFS 로 둔 크기 집합. 커밋을 거절하면 null. */
    private List<Integer> viaHg(int n, String value) throws Exception {
        Path repo = tmp.resolve("r" + n);
        assertThat(TestHg.run(tmp, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nusercache=" + tmp.resolve("uc") + "\nthreshold=" + value + "\n");
        for (int size : SIZES) {
            Files.write(repo.resolve("f" + size), "a".repeat(size).getBytes(StandardCharsets.US_ASCII));
        }
        if (TestHg.run(repo, "commit", "-Aqm", "c").rc() != 0) {
            return null;
        }
        List<Integer> lfs = new ArrayList<>();
        for (int size : SIZES) {
            if (TestHg.run(repo, "debugdata", "f" + size, "0").out().startsWith("version https://git-lfs.github.com/spec/v1")) {
                lfs.add(size);
            }
        }
        return lfs;
    }

    private static List<Integer> viaUs(String value) {
        try {
            LfsTrack t = LfsTrack.compile(null, null, value);
            List<Integer> lfs = new ArrayList<>();
            for (int size : SIZES) {
                if (t.isLfs(("f" + size).getBytes(StandardCharsets.UTF_8), size)) {
                    lfs.add(size);
                }
            }
            return lfs;
        } catch (RepoFormatException e) {
            return null;
        }
    }

    @Test
    void thresholdValuesBehaveLikeHg() throws Exception {
        int n = 0;
        for (String v : VALUES) {
            assertThat(viaUs(v)).as("threshold=[%s]", v).isEqualTo(viaHg(n++, v));
        }
    }
}
