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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * A read that knows the repository path computes the data file of a hashed name (S01 F-14) directly from the path. Searching fncache
 * would hash the entire list once per file, making bundle, clone and diff on a repository with many long names quadratic in the file count.
 * The test deletes fncache and checks that the data is still read.
 */
class HashedDataNameTest {
    @Test
    void aLongNameIsReadAndBundledWithoutSearchingTheFncache() throws Exception {
        Path work = SafeFiles.newTempDir("hashed-d");
        try {
            String path = "d".repeat(100) + "/" + "f".repeat(100);
            byte[] content = new byte[400_000]; // large enough for the index and data to be split (incompressible content)
            new Random(3).nextBytes(content);
            try (Hg hg = Hg.init().setDirectory(work.resolve("r")).call()) {
                hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a")).setMessage("m")
                        .addChange(new FileChange.Put(path, FileContent.of(content), null)).call();
            }
            Files.delete(work.resolve("r/.hg/store/fncache"));
            try (Hg hg = Hg.open(work.resolve("r"))) {
                assertThat(hg.cat().setRevision(new RevisionSelector.Rev(0)).setPath(path).call()).isEqualTo(content);
                assertThat(hg.bundle().setOutput(work.resolve("b.hg")).setSpec(BundleSpec.parse("none-v2")).setAll(true).call()
                        .changesetCount()).isEqualTo(1);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
