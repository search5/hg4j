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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.TestHg;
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
 * Compares the value syntax and meaning of {@code largefiles.minsize} (S09 G-13) with {@code hg add} of a real hg used
 * as a black box. A value of 0 means "no threshold". Accidental acceptances of Python's float syntax (negative
 * numbers, exponents, underscores, {@code inf}, {@code nan}, a trailing dot) are deliberately not followed and are
 * rejected instead.
 */
class LargefileMinSizeHgTest {
    private static final String[] VALUES = {"0.00001", "0", "-1", "abc", "1e-5", " 0.00002 ", "0,5", "inf", "nan", "1_0", "", "0.00001x",
        "+0.00001", ".00001", "1e-5_0", "-inf", "0.0", "1.", "1__0"};
    private static final int[] SIZES = {0, 5, 30};

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        tmp = SafeFiles.newTempDir("s09-minsize-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    /** Returns the set of file sizes that hg stored as largefiles for the given value, or {@code null} when hg rejects the value. */
    private List<Integer> viaHg(int n, String value) throws Exception {
        Path repo = tmp.resolve("r" + n);
        assertThat(TestHg.run(tmp, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles=\n[largefiles]\nminsize=" + value + "\n");
        Files.writeString(repo.resolve("seed.txt"), "seed\n");
        assertThat(TestHg.run(repo, "add", "--large", "seed.txt").rc()).isZero();
        assertThat(TestHg.run(repo, "commit", "-m", "s").rc()).isZero();
        for (int size : SIZES) {
            Files.write(repo.resolve("f" + size), "a".repeat(size).getBytes(StandardCharsets.US_ASCII));
        }
        TestHg.Out add = TestHg.run(repo, "add", "f0", "f5", "f30");
        if (add.rc() != 0) {
            assertThat(add.out()).contains("size must be number");
            return null;
        }
        List<Integer> large = new ArrayList<>();
        for (int size : SIZES) {
            if (Files.exists(repo.resolve(".hglf/f" + size))) {
                large.add(size);
            }
        }
        return large;
    }

    private static List<Integer> viaUs(String value) {
        LargefileRules r;
        try {
            r = LargefileRules.of(List.of(), LargefileRules.parseMinSize(value));
        } catch (IllegalArgumentException e) {
            return null;
        }
        List<Integer> large = new ArrayList<>();
        for (int size : SIZES) {
            if (r.isLarge(("f" + size).getBytes(StandardCharsets.UTF_8), size)) {
                large.add(size);
            }
        }
        return large;
    }

    @Test
    void minSizeValuesBehaveLikeHg() throws Exception {
        int n = 0;
        java.util.Set<String> refusedHere = java.util.Set.of("-1", "1e-5", "inf", "nan", "1_0", "+0.00001",
            "1e-5_0", "-inf", "1.");
        for (String v : VALUES) {
            if (refusedHere.contains(v)) {
                assertThat(viaUs(v)).as("minsize=[%s]", v).isNull();
            } else {
                assertThat(viaUs(v)).as("minsize=[%s]", v).isEqualTo(viaHg(n++, v));
            }
        }
    }

    @Test
    void notANumberIsAConfigError() {
        assertThatThrownBy(() -> LargefileRules.parseMinSize("0,5")).isInstanceOf(IllegalArgumentException.class);
    }
}
