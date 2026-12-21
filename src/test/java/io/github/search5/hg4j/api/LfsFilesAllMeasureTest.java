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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.lfs.LfsMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Index-cache measurement for lfsFiles ALL: on a repository with many LFS files, measures how long an ALL query takes when it opens the file list (filelog) of every revision.
 * The number of files comes from the environment variable {@code LFSALL_FILES} (default 3000). Results go to standard output (no pass criterion; only correct operation is checked).
 */
@Tag("measure")
class LfsFilesAllMeasureTest {
    @Test
    void listAllLfsFilesOfAWideRevision() throws Exception {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        int n = Integer.parseInt(System.getenv().getOrDefault("LFSALL_FILES", "3000"));
        Path tmp = SafeFiles.newTempDir("s09-allmeasure-");
        try {
            Path repo = tmp.resolve("r");
            assertThat(TestHg.run(tmp, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\ntrack=all()\nusercache=" + tmp.resolve("uc") + "\n");
            for (int i = 0; i < n; i++) {
                Path f = repo.resolve("d" + (i % 50) + "/f" + i);
                Files.createDirectories(f.getParent());
                Files.write(f, ("content " + i).getBytes(StandardCharsets.US_ASCII));
            }
            assertThat(TestHg.run(repo, "commit", "-Aqm", "wide").rc()).isZero();
            try (Hg hg = Hg.open(repo)) {
                for (int round = 0; round < 3; round++) {
                    long t0 = System.nanoTime();
                    int size = hg.lfsFiles().setRevision(new RevisionSelector.Rev(0)).setMode(LfsMode.ALL).call().size();
                    System.out.printf("lfsFiles ALL files=%d round=%d %d ms%n", n, round, (System.nanoTime() - t0) / 1_000_000);
                    assertThat(size).isEqualTo(n);
                }
            }
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }
}
