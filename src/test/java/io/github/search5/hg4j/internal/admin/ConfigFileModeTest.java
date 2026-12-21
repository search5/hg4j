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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S02 A-36a: writing configuration keeps the permission bits of an existing file, and a newly created file gets the umask-derived mode. */
class ConfigFileModeTest {
    private static int mode(Path p) throws Exception {
        return (Integer) Files.getAttribute(p, "unix:mode") & 07777;
    }

    @Test
    void aNewHgrcHasTheUmaskModeAndAnExistingOneKeepsItsMode() throws Exception {
        Path d = SafeFiles.newTempDir("hgrcmode");
        try {
            int plain = mode(Files.createFile(d.resolve("plain")));
            Path hgrc = d.resolve("hgrc");
            Configure.write(hgrc, List.of(new HgrcEditor.Edit("a", "b", "1")));
            assertThat(mode(hgrc)).isEqualTo(plain);
            Files.setAttribute(hgrc, "unix:mode", 0640);
            Configure.write(hgrc, List.of(new HgrcEditor.Edit("a", "b", "2")));
            assertThat(mode(hgrc)).isEqualTo(0640);
        } finally {
            SafeFiles.deleteTree(d);
        }
    }
}
