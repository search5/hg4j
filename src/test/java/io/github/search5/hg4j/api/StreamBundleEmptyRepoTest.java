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
import io.github.search5.hg4j.model.BundleResult;
import io.github.search5.hg4j.transport.BundleSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S04 E-88: a repository with no changesets produces no file for a stream bundle, just as for the non-stream formats (standard 7.2:
 * {@code no changes found}, status 1, no file).
 */
class StreamBundleEmptyRepoTest {
    @Test
    void anEmptyRepositoryWritesNoFileForStreamAndPlainSpecsAlike() throws Exception {
        Path root = SafeFiles.newTempDir("sbe");
        try {
            Path repo = root.resolve("r");
            try (Hg h = Hg.init().setDirectory(repo).call()) {
                for (String spec : new String[] {"none-v2;stream=v2", "none-streamv2", "none-v2"}) {
                    Path out = root.resolve("o-" + spec.replace(';', '_').replace('=', '_') + ".hg");
                    BundleResult r = h.bundle().setOutput(out).setSpec(BundleSpec.parse(spec)).setAll(true).call();
                    assertThat(r.written()).as(spec).isFalse();
                    assertThat(Files.exists(out)).as(spec).isFalse();
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** A stream bundle cannot take a selection of inputs. */
    @Test
    void aStreamBundleRefusesSelections() throws Exception {
        Path root = SafeFiles.newTempDir("sbe");
        try {
            try (Hg h = Hg.init().setDirectory(root.resolve("r")).call()) {
                var spec = BundleSpec.parse("none-v2;stream=v2");
                var base = java.util.List.<RevisionSelector>of(new RevisionSelector.Rev(0));
                for (BundleCommand c : new BundleCommand[] {h.bundle().setBase(java.util.List.of(io.github.search5.hg4j.NodeId.fromHex("1".repeat(40)))), h.bundle().setRevisions(base),
                        h.bundle().setExact(true)}) {
                    org.assertj.core.api.Assertions
                            .assertThatThrownBy(() -> c.setOutput(root.resolve("o.hg")).setSpec(spec).call())
                            .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRejectedException.class,
                                    e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.USAGE));
                }
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
