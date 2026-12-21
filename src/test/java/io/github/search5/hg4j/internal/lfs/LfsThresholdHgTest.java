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
 * Compares the value syntax and meaning of {@code lfs.threshold} (S09 section 2, R3b3-04) with {@code hg commit} of a real hg
 * used as a black box. Observed: 0 means "no threshold"; a file must be <b>larger</b> than the threshold to become LFS; a
 * decimal, an empty value or a non-number is a configuration error that fails the commit; a negative value fails too; unit
 * suffixes such as KB are accepted.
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

    /** The file sizes that hg stored as LFS pointers; {@code null} when hg rejects the commit. */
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
