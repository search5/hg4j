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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** Gap-filling checks for S08: R-65, R-78, R-101, R-104 (and the marker file of R-104a). */
class S08GapRulesTest {
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (S08GapRulesTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08gap-");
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

    private static List<String> names(Path top) throws IOException {
        try (Stream<Path> s = Files.walk(top)) {
            return s.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).map(p -> top.relativize(p).toString())
                    .sorted().toList();
        }
    }

    // ---- S08 R-101, R-104: fork creates no dirstate, working files, journal or undo; on the same file system it does not copy revlogs and leaves no temporary file
    @Test
    void r101r104ForkMakesNoDirstateWorkingFilesJournalOrUndoAndHardLinksTheRevlogs() throws Exception {
        Path src = copy("src", "src");
        Path dst = work.resolve("fork-dst");
        try (Hg h = Hg.open(src)) {
            assertThat(h.fork().setDestination(dst).call().hardLinked()).isTrue();
        }
        List<String> files = names(dst);
        assertThat(files).noneMatch(n -> n.equals(".hg/dirstate") || n.startsWith(".hg/undo") || n.contains("journal") || n.endsWith(".tmp")
                || n.contains("push-recv") || n.contains("tmp"));
        assertThat(files).as("작업 파일이 없다").allMatch(n -> n.startsWith(".hg/"));
        int linked = 0;
        for (String n : files) {
            if (n.startsWith(".hg/store/") && (n.endsWith(".i") || n.endsWith(".d")) && Files.exists(src.resolve(n))) {
                Object a = Files.getAttribute(src.resolve(n), "unix:ino");
                Object b = Files.getAttribute(dst.resolve(n), "unix:ino");
                assertThat(b).as(n + ": revlog 데이터를 복사하지 않고 하드 링크").isEqualTo(a);
                linked++;
            }
        }
        assertThat(linked).isGreaterThan(0);
    }

    // ---- S08 R-65: on failure the half-written output file is deleted and the repository is unchanged
    @Test
    void r65AFailingBundleLeavesNoPartialOutputAndNoTemporaryFile() throws Exception {
        Path src = copy("src", "src");
        try (Stream<Path> s = Files.walk(src.resolve(".hg/store/data"))) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                Files.write(p, new byte[0]); // makes reading a file revision fail
            }
        }
        Path out = work.resolve("out.hg");
        try (Hg h = Hg.open(src)) {
            assertThatThrownBy(() -> h.bundle().setOutput(out).setAll(true).call()).isInstanceOf(Exception.class);
        }
        assertThat(out).doesNotExist();
        try (Stream<Path> s = Files.list(work)) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.contains("out")).toList()).isEmpty();
        }
    }

    // ---- S08 R-78: hook environment HG_SOURCE=unbundle, HG_URL=bundle:<file>
    @Test
    void r78UnbundleHooksSeeSourceUnbundleAndUrlBundleColonFile() throws Exception {
        Path src = copy("src", "src");
        Path out = work.resolve("out.hg");
        try (Hg h = Hg.open(src)) {
            assertThat(h.bundle().setOutput(out).setAll(true).call().written()).isTrue();
        }
        Path dst = copy("empty", "dst");
        Files.writeString(dst.resolve(".hg/hgrc"), "[hooks]\nincoming.t = printf \"%s %s\\n\" \"$HG_SOURCE\" \"$HG_URL\" >> hooks.log\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        try (Hg h = Hg.open(dst)) {
            h.unbundle().setSource(out).call();
        }
        List<String> lines = Files.readAllLines(dst.resolve("hooks.log"));
        assertThat(lines).isNotEmpty();
        assertThat(lines.get(0)).startsWith("unbundle bundle:").endsWith("out.hg");
    }

    // ---- S08 section 3 path://, R-33: a remote-only address is rejected, and when a local source is allowed it is resolved through [paths]
    @Test
    void s3PathAliasesAreResolvedOnlyWhenLocalSourcesAreAllowed() throws Exception {
        for (boolean allowLocal : new boolean[] {false, true}) {
            Path dst = copy("empty", "dst-path-" + allowLocal);
            Files.writeString(dst.resolve(".hg/hgrc"), "[paths]\nfoo = " + copy("src", "src-path-" + allowLocal) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            var env = io.github.search5.hg4j.HgEnvironment.builder()
                    .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(allowLocal).build()).build();
            try (Hg h = Hg.open(dst, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
                if (allowLocal) {
                    assertThatThrownBy(() -> h.pull().setSource("path://none").call())
                            .isInstanceOf(io.github.search5.hg4j.errors.HgRejectedException.class).hasMessageContaining("path://none/ not found");
                    h.pull().setSource("path://foo").call();
                } else {
                    for (String source : new String[] {"path://foo", "path:foo"}) {
                        assertThatThrownBy(() -> h.pull().setSource(source).call()).as(source)
                                .isInstanceOfSatisfying(io.github.search5.hg4j.errors.HgRejectedException.class,
                                        e -> assertThat(e.kind()).isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.USAGE));
                    }
                }
            }
            Path log = dst.resolve(".hg/store/00changelog.i");
            assertThat(Files.exists(log) && Files.size(log) > 0).isEqualTo(allowLocal);
        }
    }
}
