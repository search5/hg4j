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
package vectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;

/** Tests of {@link SafeFiles}: deleting read-only trees, not following symbolic links, tolerating missing paths and refusing dangerous paths. */
class SafeFilesTest {
    @Test
    void 읽기_전용_파일과_폴더가_든_트리를_지운다() throws Exception {
        Path d = SafeFiles.newTempDir("sf-");
        Path sub = Files.createDirectories(d.resolve("a/b"));
        Path f = Files.writeString(sub.resolve("f"), "x");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("r--r--r--"));
        Files.setPosixFilePermissions(sub, PosixFilePermissions.fromString("r-xr-xr-x"));
        SafeFiles.deleteTree(d);
        assertThat(d).doesNotExist();
    }

    @Test
    void 심볼릭_링크는_따라가지_않고_링크만_지운다() throws Exception {
        Path outside = SafeFiles.newTempDir("sf-outside-");
        Path keep = Files.writeString(outside.resolve("keep"), "k");
        Path d = SafeFiles.newTempDir("sf-link-");
        Files.createSymbolicLink(d.resolve("dirlink"), outside);
        Files.createSymbolicLink(d.resolve("filelink"), keep);
        Files.createSymbolicLink(d.resolve("dangling"), Path.of("$HOST:1"));
        SafeFiles.deleteTree(d);
        assertThat(d).doesNotExist();
        assertThat(keep).hasContent("k");
        SafeFiles.deleteTree(outside);
    }

    @Test
    void 없는_경로는_조용히_넘어간다() throws Exception {
        SafeFiles.deleteTree(SafeFiles.root().resolve("none-" + System.nanoTime()));
    }

    @Test
    void 위험한_경로는_거절한다() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        assertThatThrownBy(() -> SafeFiles.deleteTree(Path.of("/"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafeFiles.deleteTree(home)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafeFiles.deleteTree(Path.of("relative/dir"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafeFiles.deleteTree(SafeFiles.root())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SafeFiles.deleteTree(SafeFiles.root().resolve("x/../..")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(home).exists();
    }
}
