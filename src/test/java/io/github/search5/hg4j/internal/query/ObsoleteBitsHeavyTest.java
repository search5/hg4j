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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** A read that asks which revisions are obsolete does not keep every marker object alive: eight reads of a store with 400,000 markers are held open at the same time. */
@Tag("heavy")
class ObsoleteBitsHeavyTest {
    @Test
    void askingForObsoletenessDoesNotRetainTheMarkers() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("obsbits-");
        try {
            Path repo = dir.resolve("r");
            assertThat(TestHg.run(dir, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("f"), "x\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "c", "-d", "0 0").rc()).isZero();
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(repo.resolve(".hg/store/obsstore"))))) {
                out.writeByte(1);
                byte[] node = new byte[20];
                for (int i = 0; i < 400_000; i++) {
                    out.writeInt(4 + 8 + 2 + 2 + 3 + 20 + 20);
                    out.writeDouble(0);
                    out.writeShort(0);
                    out.writeShort(0);
                    out.writeByte(1);
                    out.writeByte(3);
                    out.writeByte(0);
                    node[0] = (byte) (i >> 16);
                    node[1] = (byte) (i >> 8);
                    node[2] = (byte) i;
                    node[19] = 1;
                    out.write(node);
                    out.write(node);
                }
            }
            OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
            List<RepoState> held = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                RepoState st = RepoState.of(open);
                assertThat(st.isObsolete(0)).isFalse();
                held.add(st);
            }
            assertThat(held).hasSize(8);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
