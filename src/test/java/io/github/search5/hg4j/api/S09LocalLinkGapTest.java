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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S09 L-48, D-8 gap: a fork and a local pull between repositories on the same computer hard-link the objects of the transferred changesets from the source to the destination. */
class S09LocalLinkGapTest {
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (S09LocalLinkGapTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s09link-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        S08VectorTest.copyTree(repos.master().resolve(name), work.resolve(as));
        return work.resolve(as);
    }

    private static List<Path> objects(Path repo) throws IOException {
        Path dir = repo.resolve(".hg/store/lfs/objects");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).toList();
        }
    }

    private static void assertLinked(Path src, Path dst) throws IOException {
        List<Path> made = objects(dst);
        assertThat(made).isNotEmpty();
        for (Path o : made) {
            Path from = src.resolve(".hg/store/lfs/objects").resolve(dst.resolve(".hg/store/lfs/objects").relativize(o));
            assertThat(Files.exists(from)).as(o.toString()).isTrue();
            assertThat(Files.getAttribute(o, "unix:ino")).as("같은 파일 시스템이면 복사하지 않고 하드 링크: " + o.getFileName())
                    .isEqualTo(Files.getAttribute(from, "unix:ino"));
        }
    }

    @Test
    void l48d8ForkHardLinksTheLfsObjectsOfTheShownChangesets() throws Exception {
        Path src = copy("lfs", "src");
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            h.fork().setDestination(dst).call();
        }
        assertLinked(src, dst);
    }

    @Test
    void l48d8LocalPullHardLinksTheLfsObjectsOfThePulledChangesets() throws Exception {
        Path src = copy("lfs", "src");
        Path dst = copy("empty", "dst");
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            h.pull().setSource(src.toString()).call();
        }
        assertLinked(src, dst);
    }
}
