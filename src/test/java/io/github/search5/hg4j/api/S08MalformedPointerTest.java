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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.lfs.LfsFixture;
import io.github.search5.hg4j.model.ForkResult;
import io.github.search5.hg4j.model.ObjectKind;
import io.github.search5.hg4j.model.PullResult;
import io.github.search5.hg4j.model.UnfetchedObject;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 모양이 틀린 LFS 포인터를 가진 개정은 fork 가 성공하고(R-90: 객체 하나의 실패는 작업을 취소하지 않는다), 그 객체는 이름(id)이 없는 못 받은
 * 항목으로 알린다. pull 은 모양이 틀린 포인터를 거절하고 저장소를 바꾸지 않는다(R-51, GAP-E). 대리 내용을 객체 자리에 넣지 않는다.
 */
class S08MalformedPointerTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s08-badptr-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private static void assertIdLess(UnfetchedObject o) {
        assertThat(o.kind()).isEqualTo(ObjectKind.LFS);
        assertThat(o.id()).isNull();
        assertThat(o.path()).isEqualTo("a");
        assertThat(o.changeset()).isNotNull();
    }

    /**
     * 변경(S08 R-51, D-10 확정; GAP-E): 모양이 틀린 LFS 포인터가 든 개정은 pull 이 적용 전체를 취소한다(S07 R-110 5; hg 는 받는다:
     * 원본보다 엄격 허용). 전에는 pull 이 성공하고 id 없는 못 받은 항목으로 알렸다. 이미 저장소에 든 틀린 포인터를 목록에서 거르는 읽기
     * 쪽 동작(V196)은 그대로이고 fork 는 복사라 아래 시험대로 성공한다.
     */
    @Test
    void pullRejectsTheMalformedPointerAndLeavesTheRepositoryUnchanged() throws Exception {
        Path src = LfsFixture.rawRepo(tmp, "src", "version https://git-lfs.github.com/spec/v1\nnot a pointer\n".getBytes(StandardCharsets.UTF_8));
        Path dst = tmp.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
        try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.pull().setSource(src.toString()).call())
                    .hasMessageContaining("invalid lfs pointer");
        }
        assertThat(!Files.exists(dst.resolve(".hg/store/00changelog.i")) || Files.size(dst.resolve(".hg/store/00changelog.i")) == 0).isTrue();
        assertThat(Files.exists(dst.resolve(".hg/store/lfs/objects")) && Files.list(dst.resolve(".hg/store/lfs/objects")).findAny()
                .isPresent()).isFalse();
    }

    @Test
    void forkSucceedsAndListsTheMalformedPointerWithoutAnId() throws Exception {
        Path src = LfsFixture.rawRepo(tmp, "src", "garbage that is not a pointer\n".getBytes(StandardCharsets.UTF_8));
        Path dst = tmp.resolve("forked");
        try (Hg h = Hg.open(src)) {
            ForkResult r = h.fork().setDestination(dst).call();
            assertThat(r.unfetchedObjects()).singleElement().satisfies(S08MalformedPointerTest::assertIdLess);
        }
        assertThat(Files.isDirectory(dst.resolve(".hg"))).isTrue();
    }

    /**
     * R3b2-13(위험도 상): 포인터로 읽을 수 없는 여러 모양의 LFS 개정은 pull 이 거절하고 저장소를 바꾸지 않는다. 읽을 수 있는 모양이면 받고, 못 받은
     * 목록의 항목은 id 가 64자 소문자 16진 oid 이다(읽은 값을 그대로 경로나 주소에 쓰지 않음). 객체는 만들어지지 않는다.
     */
    @Test
    void oddPointerShapesNeverFailThePullOrLeakAnUnvalidatedId() throws Exception {
        String hex = "ab".repeat(32);
        String v = "version https://git-lfs.github.com/spec/v1\n";
        String[] shapes = {
            v + "oid sha256:" + hex + "\n", // size 없음
            v + "size 5\n", // oid 없음
            v + "oid sha256:" + hex.toUpperCase() + "\nsize 5\n",
            v + "oid sha256:" + hex.substring(1) + "\nsize 5\n",
            v + "oid sha256:" + hex + "\nsize -1\n",
            v + "oid sha256:" + hex + "\nsize abc\n",
            v + "oid sha256:" + hex + "\nsize 99999999999999999999\n",
            v + "oid sha256:" + hex + "\nsize 5\ngarbage after the pointer\n",
            v + "oid sha256:" + hex + "\nsize 5\nx-extra value\n",
            v + "oid sha256:../../../etc/passwd\nsize 5\n",
            v + "oid md5:" + hex + "\nsize 5\n",
            "",
            "\0\0\0",
            "x".repeat(300_000),
        };
        for (int i = 0; i < shapes.length; i++) {
            Path src = LfsFixture.rawRepo(tmp, "src" + i, shapes[i].getBytes(StandardCharsets.UTF_8));
            Path dst = tmp.resolve("dst" + i);
            Hg.init().setDirectory(dst).call().close();
            var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allowLocalSources(true).build()).build();
            try (Hg h = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                // GAP-E(S08 R-51): 포인터로 읽을 수 없는 모양은 pull 이 취소한다(저장소 불변). 읽는 모양이면 받고 못 받은 항목의 id 는
                // 64자 소문자 16진이다. 어느 쪽이든 검증하지 않은 id 를 경로나 주소에 쓰지 않는다
                PullResult r = null;
                try {
                    r = h.pull().setSource(src.toString()).call();
                } catch (io.github.search5.hg4j.errors.HgFormatException e) {
                    assertThat(e.getMessage()).as("shape " + i).contains("invalid lfs pointer");
                    assertThat(!Files.exists(dst.resolve(".hg/store/00changelog.i")) || Files.size(dst.resolve(".hg/store/00changelog.i")) == 0).as("shape " + i).isTrue();
                }
                if (r != null) {
                    assertThat(r.newNodes()).as("shape " + i).hasSize(1);
                    assertThat(r.unfetchedObjects()).as("shape " + i).allSatisfy(o -> assertThat(o.id() == null || o.id().matches("[0-9a-f]{64}"))
                            .as(String.valueOf(o.id())).isTrue());
                }
            }
            assertThat(Files.exists(dst.resolve(".hg/store/lfs/objects")) && Files.list(dst.resolve(".hg/store/lfs/objects")).findAny()
                    .isPresent()).as("objects " + i).isFalse();
        }
    }
}
