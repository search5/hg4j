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
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S16 section 4 (M-3, M-6, M-6a, M-8): {@code set:} filesets and pattern files in archive includes and excludes, and the errors for malformed patterns. */
class S16ArchivePatternTest {
    private Path work;
    private Path repo;
    private int count;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("s16arc");
        repo = work.resolve("r");
        Files.createDirectories(repo.resolve("d"));
        hg("init", ".");
        Files.writeString(repo.resolve("d/t.txt"), "text\n");
        Files.write(repo.resolve("bin"), new byte[] {'a', 0});
        hg("add", "d/t.txt", "bin");
        hg("commit", "-m", "one", "-u", "t", "-d", "0 0");
        Files.writeString(repo.resolve("new"), "n\n");
        hg("cp", "d/t.txt", "copy");
        hg("add", "new");
        hg("commit", "-m", "two", "-u", "t", "-d", "0 0");
        Files.writeString(repo.resolve("pats"), "path:d\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private void hg(String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private List<String> archive(String include) throws Exception {
        Path dest = work.resolve("out" + count++);
        try (Hg hg = Hg.open(repo)) {
            hg.archive().setRevision(new RevisionSelector.Any("1")).setFormat(io.github.search5.hg4j.query.ArchiveFormat.FILES)
                    .setDestination(dest).setMeta(false).addInclude(include).call();
        }
        try (Stream<Path> walk = Files.walk(dest)) {
            return new ArrayList<>(walk.filter(Files::isRegularFile).map(p -> dest.relativize(p).toString()).sorted().toList());
        }
    }

    @Test
    void filesetIsEvaluatedAgainstTheArchivedRevision() throws Exception {
        assertThat(archive("set:binary()")).containsExactly("bin");
        assertThat(archive("set:added()")).containsExactly("copy", "new");
        assertThat(archive("set:copied()")).containsExactly("copy");
        assertThat(archive("set:clean() and not binary()")).containsExactly("d/t.txt");
        assertThat(archive("set:grep('ext') and size('<10')")).containsExactly("copy", "d/t.txt");
        assertThat(archive("set:revs('0', **)")).containsExactly("bin", "copy", "d/t.txt", "new");
        assertThat(archive("set:revs('0', binary())")).containsExactly("bin");
    }

    @Test
    void aPatternFileUnderTheRepositoryRootIsRead() throws Exception {
        assertThat(archive("listfile:pats")).containsExactly("d/t.txt");
    }

    @Test
    void aBadPatternIsAnInputErrorAndAnUnknownRevisionIsNotFound() {
        for (String bad : new String[] {"re:(", "set:zz()", "set:binary(", "listfile:nosuch", "listfile:../x"}) {
            Throwable t = catchThrowable(() -> archive(bad));
            assertThat(t).as(bad).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
        }
        assertThat(catchThrowable(() -> archive("set:revs('nosuch', binary())")))
                .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.UNKNOWN));
    }
}
