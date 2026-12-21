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
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLookupException;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.TagInfo;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** V22: reading ({@code tags} lookup of S11 and tag creation of S14) and writing (S14 C-48, T-7) of a {@code .hgtags} that is stored through LFS. Skipped without hg. */
class V22HgtagsLfsTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final String LFS_HGTAGS = "[extensions]\nlfs =\n[lfs]\ntrack = **.hgtags\n";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileContent text(String s) {
        return FileContent.of(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    /** A repository with a first revision holding {@code a.txt} and a second revision whose {@code .hgtags} (tag {@code v1} pointing at the first revision) is stored through LFS. */
    private record Fixture(Path dir, String first, String second) {}

    private static Fixture fixture(Path work) throws Exception {
        Path dir = work.resolve("r");
        Hg.init().setDirectory(dir).setOptions(options()).call().close();
        Files.writeString(dir.resolve(".hg/hgrc"), LFS_HGTAGS, StandardCharsets.UTF_8);
        try (Hg hg = Hg.open(dir, options())) {
            NodeId first = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                    .addChange(new FileChange.Put("a.txt", text("a\n"), null)).call().node();
            NodeId second = hg.commit().setParent(new ParentSpec.Node(first)).setUser(USER).setMessage("tags").setDate(WHEN)
                    .addChange(new FileChange.Put(".hgtags", text(first.toHex() + " v1\n"), null)).call().node();
            return new Fixture(dir, first.toHex(), second.toHex());
        }
    }

    @Test
    void LFS_로_저장된_hgtags_의_태그를_조회한다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22lfs");
        try {
            Fixture f = fixture(work);
            assertThat(Files.readString(f.dir().resolve(".hg/store/requires"))).contains("lfs");
            try (Hg hg = Hg.open(f.dir(), options())) {
                List<TagInfo> tags = hg.tags().call();
                assertThat(tags).extracting(TagInfo::name).contains("v1", "tip");
                assertThat(tags.stream().filter(t -> t.name().equals("v1")).findFirst().orElseThrow().node().toHex()).isEqualTo(f.first());
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void LFS_로_저장된_hgtags_에_태그를_더하면_내용이_이어지고_다시_LFS_개정이다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22lfs");
        try {
            Fixture f = fixture(work);
            String node;
            try (Hg hg = Hg.open(f.dir(), options())) {
                node = hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(f.second()))).setNames(List.of("v2"))
                        .setTarget(NodeId.fromHex(f.second())).setUser(USER).setDate(WHEN).call().node().toHex();
            }
            TestHg.Out cat = TestHg.run(f.dir(), "cat", "-r", node, ".hgtags");
            assertThat(cat.out()).isEqualTo(f.first() + " v1\n" + f.second() + " v2\n");
            assertThat(TestHg.run(f.dir(), "verify", "-q").rc()).isZero();
            assertThat(TestHg.run(f.dir(), "tags", "-q").out()).contains("v1").contains("v2");
            // The new {@code .hgtags} content was also placed as an LFS object (the revision holds a pointer)
            String content = f.first() + " v1\n" + f.second() + " v2\n";
            String oid = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.ISO_8859_1)));
            assertThat(f.dir().resolve(".hg/store/lfs/objects").resolve(oid.substring(0, 2)).resolve(oid.substring(2))).isRegularFile();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void LFS_로_저장된_hgtags_의_태그를_지우고_옮긴다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22lfs");
        try {
            Fixture f = fixture(work);
            String rm;
            try (Hg hg = Hg.open(f.dir(), options())) {
                rm = hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(f.second()))).setNames(List.of("v1")).setRemove(true)
                        .setUser(USER).setDate(WHEN).call().node().toHex();
            }
            assertThat(TestHg.run(f.dir(), "cat", "-r", rm, ".hgtags").out())
                    .isEqualTo(f.first() + " v1\n" + f.first() + " v1\n" + "0".repeat(40) + " v1\n");
            try (Hg hg = Hg.open(f.dir(), options())) {
                assertThat(hg.tags().call()).extracting(TagInfo::name).doesNotContain("v1");
                String mv = hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(rm))).setNames(List.of("v1"))
                        .setTarget(NodeId.fromHex(rm)).setUser(USER).setDate(WHEN).call().node().toHex();
                assertThat(TestHg.run(f.dir(), "cat", "-r", mv, ".hgtags").out())
                        .isEqualTo(f.first() + " v1\n" + f.first() + " v1\n" + "0".repeat(40) + " v1\n" + "0".repeat(40) + " v1\n" + rm + " v1\n");
            }
            assertThat(TestHg.run(f.dir(), "verify", "-q").rc()).isZero();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void LFS_객체가_없으면_태그를_거절하고_저장소를_바꾸지_않는다() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v22lfs");
        try {
            Fixture f = fixture(work);
            Path objects = f.dir().resolve(".hg/store/lfs/objects");
            try (var s = Files.walk(objects)) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    Files.delete(p);
                }
            }
            long before = Files.size(f.dir().resolve(".hg/store/00changelog.i"));
            try (Hg hg = Hg.open(f.dir(), options())) {
                assertThatThrownBy(() -> hg.tag().setParent(new ParentSpec.Node(NodeId.fromHex(f.second()))).setNames(List.of("v2"))
                        .setTarget(NodeId.fromHex(f.second())).setUser(USER).setDate(WHEN).call())
                        .satisfiesAnyOf(e -> assertThat(e).isInstanceOfSatisfying(HgRejectedException.class,
                                x -> assertThat(x.kind()).isEqualTo(HgErrorKind.LFS_MISSING)),
                                e -> assertThat(e).isInstanceOfSatisfying(HgLookupException.class,
                                        x -> assertThat(x.kind()).isEqualTo(HgErrorKind.LFS_MISSING)));
            }
            assertThat(Files.size(f.dir().resolve(".hg/store/00changelog.i"))).isEqualTo(before);
            assertThat(Files.exists(f.dir().resolve(".hg/store/journal"))).isFalse();
            assertThat(Files.exists(f.dir().resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
