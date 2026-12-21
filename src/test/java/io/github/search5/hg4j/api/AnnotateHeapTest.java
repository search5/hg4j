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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Heap exhaustion during annotate (S11 AN-15, same spirit as DF-33): an {@code OutOfMemoryError} does not escape to the application but ends as a RESOURCE failure, and the handle stays usable. The injection is global, so this runs in the serial group. */
@Tag("serial")
class AnnotateHeapTest {
    @AfterEach
    void off() {
        HeapInjection.at = null;
    }

    @Test
    void outOfMemoryBecomesAResourceError() throws Exception {
        Path work = SafeFiles.newTempDir("annotate-heap");
        OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(o).call()) {
            NodeId r0 = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a")).setMessage("m")
                    .addChange(new FileChange.Put("f", FileContent.of("one\ntwo\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            NodeId r1 = hg.commit().setParent(new ParentSpec.Node(r0)).setUser(new HgUser("a")).setMessage("m")
                    .addChange(new FileChange.Put("f", FileContent.of("one\nTWO\n".getBytes(StandardCharsets.UTF_8)), null)).call().node();
            for (int nth : new int[] {1, 2}) {
                int[] count = {0};
                HeapInjection.at = p -> p.equals("annotate.read") && ++count[0] == nth;
                assertThatThrownBy(() -> hg.annotate().setRevision(r1).setPath("f").call()).as("읽기 %d 번째", nth)
                        .isInstanceOfSatisfying(HgLimitException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
                HeapInjection.at = null;
            }
            assertThat(hg.annotate().setRevision(r1).setPath("f").call().origin(1).node()).isEqualTo(r1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
