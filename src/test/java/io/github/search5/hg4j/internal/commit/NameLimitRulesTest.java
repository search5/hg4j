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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-66 (no reference vectors): in a layout without {@code fncache}, a path whose file name exceeds the OS limit (255 bytes)
 * cannot be committed. The commit fails with an error and leaves no partial writes. A layout with {@code fncache} stores such names
 * under a hashed file name, so the same path can be committed there. Skipped without hg.
 */
class NameLimitRulesTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String LONG = "a".repeat(300);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static Path newRepo(Path work, String... initConfig) throws Exception {
        String[] args = new String[3 + initConfig.length * 2];
        args[0] = "init";
        int i = 1;
        for (String c : initConfig) {
            args[i++] = "--config";
            args[i++] = c;
        }
        args[i] = "r";
        TestHg.Out o = TestHg.run(work, java.util.Arrays.copyOf(args, i + 1));
        assertThat(o.rc()).as(o.out()).isZero();
        return work.resolve("r");
    }

    private static void commit(Path dir, String path) throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put(path, FileContent.of("x\n".getBytes(StandardCharsets.ISO_8859_1)), null)).call();
        }
    }

    private static String snapshot(Path dir) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> s = Files.walk(dir.resolve(".hg"))) {
            for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                String rel = dir.relativize(p).toString();
                if (Files.isRegularFile(p) && !rel.endsWith("lock") && !rel.contains("undo") && !rel.contains("cache")) {
                    sb.append(rel).append(' ').append(Files.size(p)).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private void rejected(String... initConfig) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("namelim");
        try {
            Path dir = newRepo(work, initConfig);
            String before = snapshot(dir);
            assertThatThrownBy(() -> commit(dir, LONG)).isInstanceOf(HgException.class);
            assertThat(snapshot(dir)).as("부분 쓰기 없음").isEqualTo(before);
            assertThat(dir.resolve(".hg/store/journal")).doesNotExist();
            assertThat(dir.resolve(".hg/journal")).doesNotExist();
            // A short name still commits in the same repository
            commit(dir, "short.txt");
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void store_가_없는_배치는_긴_이름을_거절하고_부분_쓰기가_없다() throws Exception {
        rejected("format.usestore=false", "format.dotencode=false", "format.usefncache=false", "format.generaldelta=false");
    }

    @Test
    void store_만_있고_fncache_가_없는_배치도_긴_이름을_거절하고_부분_쓰기가_없다() throws Exception {
        rejected("format.usefncache=false", "format.dotencode=false");
    }

    @Test
    void fncache_가_있는_배치는_긴_이름을_해시_이름으로_커밋한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("namelim");
        try {
            Path dir = newRepo(work);
            commit(dir, LONG);
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /**
     * Boundary check against behavior observed from the real hg 7.2 when committing a file named `a` repeated n times. In the two layouts
     * without fncache, n = 252 and 253 commit, while 254 and 255 are rejected with `File name too long` (the stored file name is the
     * name plus `.i`, so the 255-byte limit applies), and the repository still passes verify. In the store layout an upper-case `A` is
     * encoded as the two bytes `_a`, so 126 of them commit and 127 are rejected; in the layout without a store there is no encoding, so
     * 127 upper-case letters also commit and rejection starts at 254. The default layout (with fncache) accepts all of these names.
     *
     * @param expectLimit whether this layout enforces the file-name limit
     * @param encodesCase whether upper-case letters are encoded into two bytes in this layout
     * @param initConfig the {@code --config} values passed to {@code hg init}
     */
    private void boundary(boolean expectLimit, boolean encodesCase, String... initConfig) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("namelim");
        try {
            Path dir = newRepo(work, initConfig);
            String[] names = {"a".repeat(252), "a".repeat(253), "a".repeat(254), "a".repeat(255), "A".repeat(127),
                "A".repeat(126)};
            boolean[] okWithLimit = {true, true, false, false, !encodesCase, true};
            for (int i = 0; i < names.length; i++) {
                String n = names[i];
                if (expectLimit && !okWithLimit[i]) {
                    String before = snapshot(dir);
                    assertThatThrownBy(() -> commit(dir, n)).as("이름 %d바이트".formatted(n.length())).isInstanceOf(HgException.class);
                    assertThat(snapshot(dir)).isEqualTo(before);
                    assertThat(dir.resolve(".hg/store/journal")).doesNotExist();
                    assertThat(dir.resolve(".hg/journal")).doesNotExist();
                } else {
                    commitOn(dir, n);
                }
            }
            TestHg.Out v = TestHg.run(dir, "verify", "-q");
            assertThat(v.rc()).as(v.out()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Follow-up commit on the {@code default} branch, so that all the names accumulate in one repository. */
    private static void commitOn(Path dir, String path) throws Exception {
        try (Hg hg = Hg.open(dir, options())) {
            hg.commit().setParent(new ParentSpec.Branch(new io.github.search5.hg4j.BranchName("default"))).setUser(USER).setMessage("m").setDate(WHEN)
                    .addChange(new FileChange.Put(path, FileContent.of("x\n".getBytes(StandardCharsets.ISO_8859_1)), null)).call();
        }
    }

    @Test
    void 경계_store_만_있는_배치_fncache_없음() throws Exception {
        boundary(true, true, "format.usefncache=false", "format.dotencode=false");
    }

    @Test
    void 경계_store_없는_배치() throws Exception {
        boundary(true, false, "format.usestore=false", "format.dotencode=false", "format.usefncache=false", "format.generaldelta=false");
    }

    @Test
    void 경계_fncache_배치는_모두_받는다() throws Exception {
        boundary(false, true);
    }
}
