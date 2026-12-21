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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * Receives a bundle containing a changeset text over 4 MiB (a commit holding hundreds of thousands of files, or a long description) that serves as the delta base
 * of the next changeset. A changelog revision that has not been published cannot be re-read from the repository file, so it must be retained regardless of its size.
 */
class LargeChangesetReceiveTest {
    @ParameterizedTest
    @ValueSource(strings = {"none-v1", "none-v2"})
    void aChangesetAfterALargeOneIsAccepted(String spec) throws Exception {
        Path work = SafeFiles.newTempDir("big-cs");
        try {
            Path bundle = work.resolve("b.hg");
            NodeId tip;
            try (Hg hg = Hg.init().setDirectory(work.resolve("src")).call()) {
                NodeId first = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a")).setMessage("long line of text\n".repeat(300_000))
                        .addChange(new FileChange.Put("f", FileContent.of("1\n".getBytes(StandardCharsets.US_ASCII)), null)).call().node();
                tip = hg.commit().setParent(new ParentSpec.Node(first)).setUser(new HgUser("a")).setMessage("second")
                        .addChange(new FileChange.Put("f", FileContent.of("2\n".getBytes(StandardCharsets.US_ASCII)), null)).call().node();
                hg.bundle().setOutput(bundle).setSpec(BundleSpec.parse(spec)).setAll(true).call();
            }
            try (Hg hg = Hg.init().setDirectory(work.resolve("dst")).call()) {
                hg.unbundle().setSource(bundle).call();
                assertThat(hg.tip().call()).isEqualTo(tip);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
