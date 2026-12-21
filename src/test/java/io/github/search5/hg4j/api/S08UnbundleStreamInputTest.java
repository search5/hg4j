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

import io.github.search5.hg4j.errors.HgFormatException;
import io.github.search5.hg4j.model.UnbundleResult;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S08 R-123: a stream input to {@code UnbundleCommand.setSource(InputStream)} follows the same rules as a file input. R-70 (an error
 * message carries the display name supplied by the application instead of a path; without a name, only the kind of error with no
 * prefix), R-71 (committed only after the input has been read to the end and verified; a truncated input cancels everything,
 * wherever it is cut).
 */
class S08UnbundleStreamInputTest {
    private static final String HG = "/usr/bin/hg";
    private static RepoBundle repos;
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of(HG)), "hg 가 없다");
        synchronized (S08UnbundleStreamInputTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08s-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private Path copy(String name, String as) throws IOException {
        Path src = repos.master().resolve(name);
        if (Files.isDirectory(src)) {
            S08VectorTest.copyTree(src, work.resolve(as));
        } else {
            Files.copy(src, work.resolve(as));
        }
        return work.resolve(as);
    }

    private List<String> log(Path repo) throws Exception {
        return List.of(S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node|short} {phase}\n")).out().split("\n"));
    }

    private boolean verifies(Path repo) throws Exception {
        return S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "verify", "-q")).rc() == 0;
    }

    @Test
    void streamErrorTextUsesTheDisplayNameAndNeverAPath() throws Exception {
        Path dst = copy("part", "dst");
        byte[] junk = Files.readAllBytes(copy("b-junk.hg", "b-junk.hg"));
        try (Hg h = Hg.open(dst)) {
            String fromFile = null;
            try {
                h.unbundle().setSource(work.resolve("b-junk.hg")).call();
            } catch (HgFormatException e) {
                fromFile = e.getMessage();
            }
            assertThatThrownBy(() -> h.unbundle().setSource(new ByteArrayInputStream(junk)).call()).isInstanceOf(HgFormatException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(work.toString()).doesNotContain("b-junk"))
                    .hasMessage(fromFile);
            assertThat(fromFile).doesNotStartWith("upload.hg: ");
            assertThatThrownBy(() -> h.unbundle().setSource(new ByteArrayInputStream(junk)).setSourceName("upload.hg").call())
                    .isInstanceOf(HgFormatException.class).hasMessageStartingWith("upload.hg: ")
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(work.toString()));
        }
        assertThat(verifies(dst)).isTrue();
    }

    @Test
    void aTruncatedStreamCancelsEverythingAtAnyCutAndACompleteOneApplies() throws Exception {
        byte[] whole = Files.readAllBytes(copy("b-none-v2.hg", "b.hg"));
        Path dst = copy("empty", "dst");
        List<String> before = log(dst);
        try (Hg h = Hg.open(dst)) {
            for (int cut : new int[] {whole.length - 1, whole.length - 4, whole.length - 8, whole.length * 3 / 4, whole.length / 2, 30}) {
                byte[] part = Arrays.copyOf(whole, cut);
                assertThatThrownBy(() -> h.unbundle().setSource(new ByteArrayInputStream(part)).setSourceName("up.hg").call())
                        .as("cut " + cut).isInstanceOf(HgFormatException.class);
                assertThat(log(dst)).as("cut " + cut).isEqualTo(before);
                assertThat(Files.exists(dst.resolve(".hg/journal"))).isFalse();
            }
            UnbundleResult r = h.unbundle().setSource(new ByteArrayInputStream(whole)).call();
            assertThat(r.newNodes()).isNotEmpty();
        }
        assertThat(verifies(dst)).isTrue();
    }

    /** R-71, R-123: even when only the tail of a compressed stream (gz, bz2, zstd) is cut, everything is cancelled. */
    @Test
    void aCompressedStreamWithATruncatedTailCancelsEverything() throws Exception {
        Path src = work.resolve("src");
        S08VectorTest.hg(work, List.of("init", src.toString()));
        Files.writeString(src.resolve("f"), "a\n".repeat(200));
        S08VectorTest.hg(work, List.of("-R", src.toString(), "commit", "-Aqm", "c", "-u", "t", "-d", "0 0"));
        for (String type : new String[] {"gzip-v1", "bzip2-v1", "gzip-v2", "bzip2-v2", "zstd-v2"}) {
            Path file = work.resolve(type + ".hg");
            S08VectorTest.hg(work, List.of("-R", src.toString(), "bundle", "-q", "-a", "-t", type, file.toString()));
            byte[] whole = Files.readAllBytes(file);
            Path dst = copy("empty", "dst-" + type);
            try (Hg h = Hg.open(dst)) {
                for (int cut : new int[] {1, 2, 4, 5, 8}) {
                    byte[] part = Arrays.copyOf(whole, whole.length - cut);
                    assertThatThrownBy(() -> h.unbundle().setSource(new ByteArrayInputStream(part)).call())
                            .as(type + " cut " + cut).isInstanceOf(HgFormatException.class);
                    assertThat(Files.exists(dst.resolve(".hg/journal"))).isFalse();
                    assertThat(Files.exists(dst.resolve(".hg/store/00changelog.i"))).as(type + " cut " + cut).isFalse();
                }
                assertThat(h.unbundle().setSource(new ByteArrayInputStream(whole)).call().newNodes()).as(type).hasSize(1);
            }
        }
    }

    /** S08 R-11(D-6): a bundle file path is not accepted as the source of a pull (even when local sources are allowed). The repository stays unchanged. */
    @Test
    void aBundleFileIsNotAcceptedAsAPullSource() throws Exception {
        Path bundle = copy("b-none-v2.hg", "b.hg");
        Path dst = copy("empty", "dst");
        List<String> before = log(dst);
        var env = io.github.search5.hg4j.HgEnvironment.builder()
                .addressPolicy(io.github.search5.hg4j.transport.AddressPolicy.builder().allowLocalSources(true).build()).build();
        try (Hg h = Hg.open(dst, io.github.search5.hg4j.OpenOptions.defaults().environment(env))) {
            assertThatThrownBy(() -> h.pull().setSource(bundle.toString()).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgTransportException.class)
                    .satisfies(e -> assertThat(((io.github.search5.hg4j.errors.HgTransportException) e).kind())
                            .isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.REMOTE_NOT_FOUND));
        }
        assertThat(log(dst)).isEqualTo(before);
        assertThat(verifies(dst)).isTrue();
    }
}
