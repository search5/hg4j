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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S12 M-6: reads must be safe concurrently with writes. A revision that a transaction not yet finished appended to a filelog is not read. */
class S12PendingRevisionTest {
    @Test
    void aFilelogRevisionBeyondTheVisibleChangelogIsNotRead() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (SigLab lab = new SigLab()) {
            Path a = lab.newRepo("a");
            Files.writeString(a.resolve(".hgsigs"), "0".repeat(39) + "1 0 AAAAAAAA\n");
            lab.hgOut(a, null, "add", ".hgsigs");
            lab.hgOut(a, null, "commit", "-m", "s1", "-d", "1700000002 0");
            Path b = lab.root.resolve("b");
            lab.runFull(lab.root, lab.env(null), null, "cp", "-a", a.toString(), b.toString());
            Files.writeString(a.resolve(".hgsigs"), "0".repeat(39) + "2 0 AAAAAAAA\n", StandardOpenOption.APPEND);
            lab.hgOut(a, null, "commit", "-m", "s2", "-d", "1700000003 0");
            // b's changelog is unchanged and only the filelog is ahead (the look of an in-flight push or commit)
            String index = ".hg/store/data/~2ehgsigs.i";
            Files.copy(a.resolve(index), b.resolve(index), StandardCopyOption.REPLACE_EXISTING);

            List<SignatureEntry> read = lab.lib(b, Instant.now(), List.of());

            assertThat(read).extracting(SignatureEntry::targetNode).containsExactly("0".repeat(39) + "1");
        }
    }
}
