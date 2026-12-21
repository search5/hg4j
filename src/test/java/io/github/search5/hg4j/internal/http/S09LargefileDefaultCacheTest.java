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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 F-97b: without explicit configuration the server neither reads nor writes the default user cache
 * ({@code $XDG_CACHE_HOME/largefiles} or {@code $HOME/.cache/largefiles}; the real hg 7.2 writes there on commit).
 * If the repository lacks an object, its content is not served even when the cache holds an entry of the same name.
 */
class S09LargefileDefaultCacheTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static long filesUnder(Path dir) throws Exception {
        if (!Files.exists(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void 기본_캐시_폴더는_읽지도_쓰지도_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("lfdef");
        try {
            Path home = work.resolve("home");
            Path xdg = work.resolve("xdg");
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of(
                    "HGRCPATH", "", "PATH", "/usr/bin:/bin", "HOME", home.toString(), "XDG_CACHE_HOME", xdg.toString())).build());
            // The repository must already carry the largefiles requirement (the reference repository does) for the in-memory commit to turn pattern-matched files into largefiles
            Path repo = vectors.Vectors.bundle("S14", "repos.tar.xz").freshCopy("large").resolve("large");
            Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n[largefiles]\npatterns = *.big\nminsize = 1\n");
            byte[] content = "only in a user cache\n".getBytes(StandardCharsets.UTF_8);
            String sha = S09Support.sha1(content);
            try (Hg hg = Hg.open(repo, options)) {
                NodeId tip = hg.resolve().setName("tip").call();
                NodeId node = hg.commit().setParent(new ParentSpec.Node(tip)).setUser(USER).setMessage("1").setDate(WHEN)
                        .addChange(new FileChange.Put("x.big", FileContent.of(content), null)).call().node();
                Path object = repo.resolve(".hg/largefiles").resolve(sha);
                assertThat(object).hasBinaryContent(content);
                assertThat(filesUnder(home) + filesUnder(xdg)).as("커밋은 기본 캐시에 쓰지 않는다").isZero();
                for (Path cache : new Path[] {home.resolve(".cache/largefiles"), xdg.resolve("largefiles")}) {
                    Files.createDirectories(cache);
                    Files.write(cache.resolve(sha), content);
                }
                Files.delete(object);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                assertThatThrownBy(() -> hg.cat().setRevision(node).setPath("x.big").copyTo(out))
                        .isInstanceOf(Exception.class);
                assertThat(out.size()).as("캐시의 내용이 새지 않는다").isZero();
                assertThat(object).doesNotExist();
                // Items 547 and 10004: the verify and bundle paths do not consult the default cache either
                var report = hg.verify().setCheckLargefiles(true).setCheckAllLargefileRevisions(true)
                        .setCheckLargefileContents(true).call();
                assertThat(report.ok()).as("캐시에 같은 내용이 있어도 저장소에 없는 객체는 없는 것: " + report).isFalse();
                ByteArrayOutputStream bundle = new ByteArrayOutputStream();
                hg.bundle().setAll(true).setSpec(io.github.search5.hg4j.transport.BundleSpec.parse("none-v2")).setSink(bundle).call();
                assertThat(bundle.toString(StandardCharsets.ISO_8859_1)).doesNotContain("only in a user cache");
                assertThat(object).doesNotExist();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
