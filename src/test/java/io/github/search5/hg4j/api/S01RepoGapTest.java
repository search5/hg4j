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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.model.MergeOutcome;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 재감사 2차 ② 보강(S01): F-33 서버는 {@code .hg/wcache} 를 읽지도 쓰지도 않고 {@code .hg/cache} 에는 라이브러리 전용 {@code hg4j-branchcache} 한 파일만 둔다, F-79 init 은 dirstate 를 만들지 않는다,
 * F-81 서버의 쓰기는 dirstate 를 고치지 않는다, F-94 share 를 만들지 않는다.
 */
class S01RepoGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static NodeId commit(Hg hg, ParentSpec p, String msg, FileChange... changes) throws Exception {
        var c = hg.commit().setParent(p).setUser(USER).setMessage(msg).setDate(WHEN);
        for (FileChange f : changes) {
            c.addChange(f);
        }
        return c.call().node();
    }

    private static long filesIn(Path dir) throws Exception {
        if (!Files.exists(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void S01_F_33_F_79_F_81_F_94_서버_쓰기와_읽기는_캐시와_dirstate_와_share_를_만들지_않는다() throws Exception {
        Path w = SafeFiles.newTempDir("s01f33");
        try {
            Path repo = w.resolve("r");
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(options()).call()) {
                assertThat(Files.exists(repo.resolve(".hg/dirstate"))).as("F-79 init 은 dirstate 를 만들지 않는다").isFalse();
                NodeId base = commit(hg, new ParentSpec.Root(), "base", put("a", "a\n"));
                // 작업 사본이 있는 저장소처럼 dirstate 를 놓아 두고 바이트까지 그대로인지 본다
                byte[] dirstate = new byte[40 + 17]; // 부모 둘(base, 영) 뒤에 항목 한 줄 모양의 바이트
                System.arraycopy(base.toBytes(), 0, dirstate, 0, 20);
                for (int i = 40; i < dirstate.length; i++) {
                    dirstate[i] = (byte) i;
                }
                Files.write(repo.resolve(".hg/dirstate"), dirstate);
                NodeId x = commit(hg, new ParentSpec.Node(base), "x", put("x", "x\n"));
                NodeId y = commit(hg, new ParentSpec.Node(base), "y", put("y", "y\n"));
                MergeOutcome m = hg.merge().setP1(x).setP2(y).setUser(USER).setMessage("m").setDate(WHEN).call();
                assertThat(m).isInstanceOf(MergeOutcome.Created.class);
                hg.tag().setNames(List.of("v1")).setTarget(base).setParent(new ParentSpec.Node(((MergeOutcome.Created) m).node())).setUser(USER)
                        .setMessage("tag").setDate(WHEN).call();
                hg.bookmark().setName("bk").setTarget(base).call();
                hg.phase().setRevisions(List.of(y)).setPhase(Phase.SECRET).setForce(true).call();
                // 읽기 명령도 캐시를 만들지 않는다
                assertThat(hg.tip().call().isZero()).isFalse();
                assertThat(hg.tags().call()).isNotNull();
                assertThat(hg.branches().call()).isNotEmpty();
                try (var log = hg.log().setStart(x).call()) {
                    for (var cs : log) {
                        assertThat(cs).isNotNull();
                    }
                }
                assertThat(hg.verify().call()).isNotNull();
                assertThat(Files.readAllBytes(repo.resolve(".hg/dirstate"))).as("F-81 쓰기가 dirstate 를 바꾸지 않는다").isEqualTo(dirstate);
            }
            // F-33a: 쓰기 경로는 branch 캐시 한 파일만 만들 수 있고, 그 밖의 캐시는 만들지 않는다
            Path cacheDir = repo.resolve(".hg/cache");
            if (Files.exists(cacheDir)) {
                try (Stream<Path> s = Files.walk(cacheDir)) {
                    assertThat(s.filter(Files::isRegularFile).map(p -> cacheDir.relativize(p).toString()).toList())
                            .as("F-33 .hg/cache").isSubsetOf("hg4j-branchcache");
                }
            }
            assertThat(filesIn(repo.resolve(".hg/wcache"))).as("F-33 .hg/wcache").isZero();
            assertThat(Files.exists(repo.resolve(".hg/sharedpath"))).as("F-94").isFalse();
            try (Stream<Path> s = Files.list(w)) {
                assertThat(s.map(p -> p.getFileName().toString()).toList()).as("저장소 밖에 아무것도 만들지 않는다").containsExactly("r");
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
