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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Inputs to a pull from a local source (S08 R-114, R-115, 00 1.6): progress monitoring, cancellation, the deadline and the cap on total received bytes also apply to a local source,
 * while credentials, the LFS URL, clone bundles and stream do not apply to a local source (accepting them gives the same result).
 */
class LocalPullOptionsApiTest {
    private static RepoBundle repos;
    private Path work;

    private static final class Rec implements HgProgressMonitor {
        final AtomicBoolean cancel = new AtomicBoolean();
        final List<String> events = new ArrayList<>();

        @Override
        public void beginTask(String title, long totalWork) {
            events.add("begin");
        }

        @Override
        public void update(long completed) {
            events.add("update");
        }

        @Override
        public void endTask() {
            events.add("end");
        }

        @Override
        public boolean isCancelled() {
            return cancel.get();
        }

        long count(String what) {
            return events.stream().filter(what::equals).count();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        synchronized (LocalPullOptionsApiTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("lpull-");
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

    private static Hg open(Path repo) throws Exception {
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        return Hg.open(repo, OpenOptions.defaults().environment(env));
    }

    private List<String> log(Path repo) throws Exception {
        return List.of(S08VectorTest.hg(work, S08VectorTest.repoArgs(repo, "log", "--hidden", "-r", "sort(all(), node)", "-T",
                "{node|short} {phase}\n")).out().split("\n"));
    }

    @Test
    void cancelDeadlineAndProgressApplyToALocalSource() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        List<String> before = log(dst);
        try (Hg h = open(dst)) {
            Rec cancelled = new Rec();
            cancelled.cancel.set(true);
            assertThatThrownBy(() -> h.pull().setSource(src.toString()).setProgressMonitor(cancelled).call())
                    .isInstanceOf(HgCancelledException.class).extracting(e -> ((HgCancelledException) e).kind())
                    .isEqualTo(HgErrorKind.CANCELLED);
            assertThat(cancelled.count("begin")).isPositive().isEqualTo(cancelled.count("end"));
            assertThatThrownBy(() -> h.pull().setSource(src.toString()).setTimeout(Duration.ofNanos(1)).call())
                    .isInstanceOf(HgCancelledException.class).extracting(e -> ((HgCancelledException) e).kind())
                    .isEqualTo(HgErrorKind.TIMEOUT);
            assertThat(log(dst)).isEqualTo(before);
            Rec progress = new Rec();
            assertThat(h.pull().setSource(src.toString()).setProgressMonitor(progress).call().newNodes()).isNotEmpty();
            assertThat(progress.count("begin")).isPositive().isEqualTo(progress.count("end"));
            assertThat(progress.count("update")).isPositive();
        }
    }

    @Test
    void maxReceiveBytesAppliesToALocalSource() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        List<String> before = log(dst);
        try (Hg h = open(dst)) {
            assertThatThrownBy(() -> h.pull().setSource(src.toString()).setMaxReceiveBytes(10L).call())
                    .isInstanceOf(HgLimitException.class).extracting(e -> ((HgLimitException) e).kind())
                    .isEqualTo(HgErrorKind.LIMIT_EXCEEDED);
            assertThat(log(dst)).isEqualTo(before);
            assertThat(Files.list(dst.resolve(".hg")).filter(f -> f.getFileName().toString().startsWith("pull-")).count()).isZero();
            assertThat(h.pull().setSource(src.toString()).setMaxReceiveBytes(10_000_000L).call().newNodes()).isNotEmpty();
        }
    }

    @Test
    void remoteOnlyInputsDoNotChangeALocalPull() throws Exception {
        Path src = copy("src", "src");
        Path dst = copy("empty", "dst");
        Path dst2 = copy("empty", "dst2");
        PullResult plain;
        try (Hg h = open(dst)) {
            plain = h.pull().setSource(src.toString()).call();
        }
        try (Hg h = open(dst2)) {
            PullResult r = h.pull().setSource(src.toString()).setCredentials(Credentials.password("u", "p".toCharArray()))
                    .setLfsUrl("https://lfs.invalid/").setLfsUrlFromSource(true).setUseCloneBundles(true).setStream(true).call();
            assertThat(r.newNodes()).isEqualTo(plain.newNodes());
            assertThat(r.usedCloneBundle()).isFalse();
        }
        assertThat(log(dst2)).isEqualTo(log(dst));
    }
}
