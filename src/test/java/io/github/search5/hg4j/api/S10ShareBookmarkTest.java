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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S10 5.1 B-35 와 S02 A-90(원본보다 엄격): {@code .hg/shared} 에 {@code bookmarks} 가 있고 {@code bookmarksinstore} 가 아닌 share 를
 * 통한 bookmark 쓰기는 거절하고(그 요청 전체를 되돌림) 원본의 파일을 바이트까지 그대로 둔다. bookmark 를 바꾸지 않는 받기는 된다.
 */
class S10ShareBookmarkTest {
    private static NodeId rev(Hg hg, int r) throws Exception {
        return hg.includingSecret().resolve().setSelector(new RevisionSelector.Rev(r)).call();
    }

    /** 원본 {@code line} 과 그 share({@code share}); {@code sharedList} 가 {@code .hg/shared} 의 내용(없으면 파일 없음). */
    private static Path[] makeShare(Path root, String sharedList) throws Exception {
        Path src = root.resolve("line");
        Path share = root.resolve("share");
        Files.createDirectories(share.resolve(".hg"));
        String req = Files.readString(src.resolve(".hg/requires"), StandardCharsets.ISO_8859_1);
        Files.writeString(share.resolve(".hg/requires"), req + "shared\n", StandardCharsets.ISO_8859_1);
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        if (sharedList != null) {
            Files.writeString(share.resolve(".hg/shared"), sharedList, StandardCharsets.ISO_8859_1);
        }
        return new Path[] {src, share};
    }

    private static byte[] bytes(Path p) throws Exception {
        return Files.exists(p) ? Files.readAllBytes(p) : null;
    }

    @Test
    void bookmarkWriteThroughSharedBookmarksIsRejectedAndLeavesSourceUntouched() throws Exception {
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path[] p = makeShare(root, "bookmarks\n");
            byte[] before = bytes(p[0].resolve(".hg/bookmarks"));
            try (Hg hg = Hg.open(p[1])) {
                NodeId two = rev(hg, 2);
                assertThatThrownBy(() -> hg.bookmark().setName("m1").setTarget(two).call())
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BOOKMARK));
            }
            assertThat(bytes(p[0].resolve(".hg/bookmarks"))).isEqualTo(before);
            assertThat(p[0].resolve(".hg/store/journal")).doesNotExist();
            assertThat(p[0].resolve(".hg/store/lock")).doesNotExist();
            assertThat(p[1].resolve(".hg/bookmarks")).doesNotExist();
            // 읽기는 된다(F-90)
            try (Hg hg = Hg.open(p[1])) {
                assertThat(hg.bookmarks().call()).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void pullThatChangesBookmarksThroughSharedBookmarksIsRejectedButPullWithoutBookmarkChangeIsAllowed() throws Exception {
        var bundle = Vectors.bundle("S10", "repos.tar.xz");
        Path root = bundle.freshCopy("line");
        Path other = bundle.freshCopy("line");
        try {
            Path[] p = makeShare(root, "bookmarks\n");
            Path srcRepo = other.resolve("line");
            byte[] before;
            try (Hg s = Hg.open(srcRepo)) {
                NodeId two = rev(s, 2);
                Files.writeString(srcRepo.resolve(".hg/bookmarks"), two + " newbm\n", StandardCharsets.ISO_8859_1);
            }
            before = bytes(p[0].resolve(".hg/bookmarks"));
            HgEnvironment env = HgEnvironment.builder()
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg hg = Hg.open(p[1], OpenOptions.defaults().environment(env))) {
                assertThatThrownBy(() -> hg.pull().setSource(srcRepo.toString()).call())
                        .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.BOOKMARK));
            }
            assertThat(bytes(p[0].resolve(".hg/bookmarks"))).isEqualTo(before);
            assertThat(p[0].resolve(".hg/store/journal")).doesNotExist();
            // 원본의 bookmark 를 지우면 바뀌는 bookmark 가 없어 받기는 된다
            Files.deleteIfExists(srcRepo.resolve(".hg/bookmarks"));
            try (Hg hg = Hg.open(p[1], OpenOptions.defaults().environment(env))) {
                hg.pull().setSource(srcRepo.toString()).call();
            }
            assertThat(Arrays.equals(bytes(p[0].resolve(".hg/bookmarks")), before)).isTrue();
        } finally {
            SafeFiles.deleteTree(root);
            SafeFiles.deleteTree(other);
        }
    }

    @Test
    void shareWithoutSharedBookmarksWritesItsOwnBookmarks() throws Exception {
        Path root = Vectors.bundle("S10", "repos.tar.xz").freshCopy("line");
        try {
            Path[] p = makeShare(root, null);
            byte[] before = bytes(p[0].resolve(".hg/bookmarks"));
            try (Hg hg = Hg.open(p[1])) {
                hg.bookmark().setName("m1").setTarget(rev(hg, 2)).call();
                assertThat(hg.bookmarks().call()).hasSize(1);
            }
            assertThat(p[1].resolve(".hg/bookmarks")).exists();
            assertThat(bytes(p[0].resolve(".hg/bookmarks"))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
