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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 깨진 bookmark 이름을 hg 클라이언트가 HTTP push 로 올릴 때 서버의 거절이 클라이언트 화면에 어떤 글로 나오는지를
 * 실제 hg 로 확인한다(종료 코드 255, 화면 글은 아래 단정). 이름 앞 공백과 tip 은 클라이언트가 .hg/bookmarks 에서 읽어 그대로 올린다.
 * 콜론 이름과 점 이름은 클라이언트가 먼저 이름을 개정으로 풀어 서버에 닿지 않아 관찰 대상이 아니다.
 */
class BrokenBookmarkNamePushHgTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        tmp = SafeFiles.newTempDir("brokenbm-");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(tmp);
    }

    @Test
    void aBrokenBookmarkNamePushIsRefusedAndTheRepositoryIsUnchanged() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path src = tmp.resolve("src");
        assertThat(TestHg.run(tmp, "init", src.toString()).rc()).isZero();
        Files.writeString(src.resolve("f"), "x\n");
        assertThat(TestHg.run(src, "commit", "-q", "-A", "-m", "0", "-u", "t", "-d", "0 0").rc()).isZero();
        String node = TestHg.run(src, "log", "-r", "0", "-T", "{node}").out().trim();
        Path dst = tmp.resolve("dst");
        Hg.init().setDirectory(dst).call().close();
        try (Hg h = Hg.open(dst)) {
            var server = io.github.search5.hg4j.server.HgHttpServer.builder(h, io.github.search5.hg4j.server.HgServerPolicy.defaults())
                    .enforceWebPermissions(false).allowAnonymousPush(true).allowBatchedWrites(true).build();
            try (var c = new io.github.search5.hg4j.internal.http.MiniContainer(server::service)) {
                for (String name : new String[] {" lead", "tip"}) {
                    Files.writeString(src.resolve(".hg/bookmarks"), node + " " + name + "\n");
                    var out = TestHg.run(src, "push", "-B", name, "http://127.0.0.1:" + c.port() + "/");
                    // 실제 hg 7.2 클라이언트의 화면(2026-12-11 관찰): changeset 을 보낸 뒤 서버의 거절 글과 중단 글이 나온다
                    assertThat(out.rc()).as(name).isEqualTo(255);
                    assertThat(out.out()).as(name).contains("remote: transaction abort!", "remote: rollback completed",
                            "remote: invalid bookmark name", "abort: push failed on remote");
                }
            }
        }
        assertThat(TestHg.run(dst, "bookmarks").out()).contains("no bookmarks set");
        assertThat(TestHg.run(dst, "log", "-T", "{node}").out().trim()).isEmpty();
    }
}
