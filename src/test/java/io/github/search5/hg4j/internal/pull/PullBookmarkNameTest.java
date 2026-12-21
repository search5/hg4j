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
package io.github.search5.hg4j.internal.pull;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.SkippedBookmark;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * pull 로 받는 이름도 wire 수신과 같이 개정 지정으로 읽힐 수 있으면 만들거나 옮기지 않는다. hg 7.2 는
 * 모두 받는다(로컬, ssh pull 관찰 2026-12-08). 보안 근거(이름 혼동)로 더 엄격하다.
 */
class PullBookmarkNameTest {
    @Test
    void namesThatReadAsRevisionsAreSkipped() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pullbm-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "a\n");
            assertThat(TestHg.run(src, "ci", "-qAm", "a", "-d", "2 0").rc()).isZero();
            String node = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
            StringBuilder marks = new StringBuilder();
            for (String name : new String[] {"-3", ".", "007", "5", "a:b", "null", "ok name", "tip"}) {
                marks.append(node).append(' ').append(name).append('\n');
            }
            Files.writeString(src.resolve(".hg/bookmarks"), marks);
            Path dst = dir.resolve("dst");
            assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
            var options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build());
            PullResult result;
            try (Hg hg = Hg.open(dst, options)) {
                result = hg.pull().setSource(src.toString()).call();
            }
            assertThat(Files.readString(dst.resolve(".hg/bookmarks"))).isEqualTo(node + " ok name\n");
            assertThat(result.skippedBookmarks()).hasSize(7)
                    .allMatch(s -> s.reason() == SkippedBookmark.Reason.INVALID_NAME);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /**
     * 545번 10205, 10206(B-57b): 건너뛰는 이름을 {@code -B} 로 지정해도 그 이름만 건너뛰고 pull 은 성공한다(받을 changeset 은
     * 그 bookmark 의 것). 로컬 경로와 http 원격이 같다.
     */
    @Test
    void aRequestedNameThatIsSkippedStillSelectsItsChangesets() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pullbm-");
        try {
            Path src = dir.resolve("src");
            assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
            Files.writeString(src.resolve("a"), "a\n");
            assertThat(TestHg.run(src, "ci", "-qAm", "a", "-d", "2 0").rc()).isZero();
            String node = TestHg.run(src, "log", "-r", "tip", "-T", "{node}").out().trim();
            Files.writeString(src.resolve("b"), "b\n");
            assertThat(TestHg.run(src, "ci", "-qAm", "b", "-d", "3 0").rc()).isZero();
            Files.writeString(src.resolve(".hg/bookmarks"), node + " tip\n" + node + " ok\n");
            var options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).allow("127.0.0.1").build()).build());
            try (var serve = new io.github.search5.hg4j.api.RemoteFixtures.HgServe(dir, src, java.util.List.of())) {
                for (String source : new String[] {src.toString(), "http://127.0.0.1:" + serve.port + "/"}) {
                    Path dst = SafeFiles.newTempDir("pullbm-dst-");
                    try {
                        assertThat(TestHg.run(dst, "init").rc()).isZero();
                        PullResult result;
                        try (Hg hg = Hg.open(dst, options)) {
                            result = hg.pull().setSource(source).setBookmarks(java.util.List.of("tip")).call();
                        }
                        assertThat(TestHg.run(dst, "log", "-T", "{node}").out()).as(source).isEqualTo(node);
                        assertThat(result.skippedBookmarks()).as(source).extracting(SkippedBookmark::reason)
                                .containsExactly(SkippedBookmark.Reason.INVALID_NAME);
                    } finally {
                        SafeFiles.deleteTree(dst);
                    }
                }
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
