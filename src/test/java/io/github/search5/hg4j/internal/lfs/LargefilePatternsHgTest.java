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
import io.github.search5.hg4j.internal.config.ConfigValues;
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
 * Compares the pattern kinds and error cases of {@code largefiles.patterns} (S09 G-13, R3b2-23) with {@code hg add} of
 * a real hg: for the same value, the set of files hg stores as largefiles equals the verdict of
 * {@link LargefileRules}, and a pattern hg rejects (an invalid regular expression, an unreadable list file) is also
 * rejected here as a configuration error.
 */
class LargefilePatternsHgTest {
    private static final String[] PATHS = {"a.jpg", "b.txt", "sub/c.jpg"};
    private static final String[] VALUES = {"re:(", "bogus:x", "glob:*.jpg", "*.jpg", "  *.jpg  ", "path:sub", "listfile:x", "rootglob:*.jpg",
        "relglob:*.jpg", "re:\\.jpg$", "syntax:glob", "glob:sub/*", "sub", "re:^b", "*.jpg b.txt"};

    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        tmp = SafeFiles.newTempDir("s09-patterns-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    private List<String> viaHg(int n, String value) throws Exception {
        Path repo = tmp.resolve("r" + n);
        assertThat(TestHg.run(tmp, "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles=\n[largefiles]\nminsize=10\npatterns=" + value + "\n");
        Files.writeString(repo.resolve("seed.txt"), "seed\n");
        assertThat(TestHg.run(repo, "add", "--large", "seed.txt").rc()).isZero();
        assertThat(TestHg.run(repo, "commit", "-m", "s").rc()).isZero();
        for (String p : PATHS) {
            Path f = repo.resolve(p);
            Files.createDirectories(f.getParent());
            Files.writeString(f, "x\n");
        }
        if (TestHg.run(repo, "add", "a.jpg", "b.txt", "sub/c.jpg").rc() != 0) {
            return null;
        }
        List<String> large = new ArrayList<>();
        for (String p : PATHS) {
            if (Files.exists(repo.resolve(".hglf").resolve(p))) {
                large.add(p);
            }
        }
        return large;
    }

    private static List<String> viaUs(String value) {
        try {
            LargefileRules r = LargefileRules.of(ConfigValues.parseList(value), 10);
            List<String> large = new ArrayList<>();
            for (String p : PATHS) {
                if (r.isLarge(p.getBytes(StandardCharsets.UTF_8), 2)) {
                    large.add(p);
                }
            }
            return large;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Test
    void patternKindsAndErrorsBehaveLikeHg() throws Exception {
        int n = 0;
        List<String> diffs = new ArrayList<>();
        for (String v : VALUES) {
            List<String> hg = viaHg(n++, v);
            List<String> us = viaUs(v);
            if (!java.util.Objects.equals(hg, us)) {
                diffs.add("[" + v + "] hg=" + hg + " us=" + us);
            }
        }
        assertThat(diffs).isEmpty();
    }
}
