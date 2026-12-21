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
import org.junit.jupiter.api.Test;

/** Tests of {@link RepoBundle}: repository names, independent writable copies, hard link preservation and rejection of bad names. */
class RepoBundleTest {
    @Test
    void 묶음의_저장소_이름을_보인다() throws Exception {
        RepoBundle b = Vectors.bundle("S01", "repos.tar.xz");
        assertThat(b.names()).contains("basic", "names", "names-nodotencode", "tree", "lfs", "censored");
    }

    @Test
    void 복사본은_시험마다_새로_만들어지고_서로_영향이_없다() throws Exception {
        RepoBundle b = Vectors.bundle("S01", "repos.tar.xz");
        Path c1 = b.freshCopy("basic");
        Path c2 = b.freshCopy("basic");
        assertThat(c1).isNotEqualTo(c2);
        Path r1 = c1.resolve("basic/.hg/requires");
        String before = Files.readString(r1);
        Files.writeString(r1, "changed\n");
        assertThat(Files.readString(c2.resolve("basic/.hg/requires"))).isEqualTo(before);
        assertThat(Files.readString(b.master().resolve("basic/.hg/requires"))).isEqualTo(before);
        SafeFiles.deleteTree(c1);
        SafeFiles.deleteTree(c2);
        assertThat(b.master().resolve("basic/.hg/requires")).exists();
    }

    @Test
    void 함께_복사한_저장소의_하드_링크는_유지된다() throws Exception {
        RepoBundle b = Vectors.bundle("S01", "repos2.tar.xz");
        Path c = b.freshCopy("chain-a-R", "chain-b-R");
        Path a = c.resolve("chain-a-R/.hg/store/00changelog.i");
        Path bb = c.resolve("chain-b-R/.hg/store/00changelog.i");
        assertThat(Files.isSameFile(a, bb)).isTrue();
        Path m = b.master().resolve("chain-a-R/.hg/store/00changelog.i");
        assertThat(Files.isSameFile(a, m)).isFalse();
        SafeFiles.deleteTree(c);
    }

    @Test
    void 없는_저장소와_이상한_이름은_거절한다() throws Exception {
        RepoBundle b = Vectors.bundle("S01", "repos.tar.xz");
        assertThatThrownBy(() -> b.freshCopy("nope")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.freshCopy("../x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.freshCopy("a/b")).isInstanceOf(IllegalArgumentException.class);
    }
}
