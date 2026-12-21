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
 * Uses a real hg to check what text the client prints when it pushes a broken bookmark name over HTTP and the server rejects it (exit code 255; the expected output is asserted below).
 * Names with leading whitespace and the name tip are read by the client from .hg/bookmarks and sent as they are.
 * Names containing a colon or a dot are not observable here: the client first resolves the name as a revision, so the push never reaches the server.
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
                    // Output of a real hg 7.2 client (observed 2026-12-11): after sending the changesets it prints the server rejection text followed by the abort text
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
