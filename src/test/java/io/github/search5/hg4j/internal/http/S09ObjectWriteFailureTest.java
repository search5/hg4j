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

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.lfs.LfsObjectDir;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S09 L-34a (no temporary file remains after a failed write), L-34b (a limit of zero or less is rejected when the
 * configuration is built) and G-5b (an existing corrupt object and {@code putlfile}).
 */
class S09ObjectWriteFailureTest {
    private static final byte[] NEW = "a new object body\n".getBytes(StandardCharsets.UTF_8);
    private static final String LARGE_RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlargefiles =\n"
            + "[format]\nuse-persistent-nodemap = false\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    private static RawHttp.Response put(int port, String oid, byte[] body) throws Exception {
        return RawHttp.send(port, "PUT", "/.hg/lfs/objects/" + oid,
                List.<String[]>of(new String[] {"Content-Type", "application/octet-stream"}), body);
    }

    @Test
    void aFailedRenameAnswers5xxAndLeavesNoTemporaryFile() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            Path file = S09Support.objectFile(fx.repo, oid);
            Files.createDirectories(file.resolve("occupied")); // a non-empty directory occupies the object's name, so the final rename fails
            assertThat(put(fx.port(), oid, NEW).status()).isBetween(500, 599);
            assertThat(Files.isDirectory(file.resolve("occupied"))).isTrue();
            try (var s = Files.list(file.getParent())) {
                assertThat(s.map(p -> p.getFileName().toString())).containsExactly(file.getFileName().toString());
            }
        }
    }

    @Test
    void aReadFailureInTheMiddleLeavesNothingBehind() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            LfsObjectDir dir = LfsObjectDir.of(RepoLayout.open(fx.repo));
            InputStream failing = new SequenceInputStream(new ByteArrayInputStream(NEW, 0, 4), new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new IOException("disk gone");
                }
            });
            assertThatThrownBy(() -> dir.put(oid, failing, NEW.length, -1)).isInstanceOf(IOException.class);
            assertThat(Files.exists(S09Support.objectFile(fx.repo, oid))).isFalse();
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
        }
    }

    @Test
    void anUploadLimitOfZeroOrLessIsRejectedWhenTheLimitsAreBuilt() {
        for (long v : new long[] {0, -1}) {
            assertThatThrownBy(() -> HgLimits.builder().uploadObjectMaxBytes(v).build()).as("%d", v)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(HgLimits.builder().uploadObjectMaxBytes(null).build().uploadObjectMaxBytes()).isNull();
    }

    private static RawHttp.Response putl(int port, String sha, byte[] body) throws Exception {
        return RawHttp.send(port, "POST", "/?cmd=putlfile&sha=" + sha,
                List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}), body);
    }

    private static String stat(int port, String sha) throws Exception {
        return RawHttp.get(port, "/?cmd=statlfile&sha=" + sha).text();
    }

    @Test
    void putlfileOnADamagedObject() throws Exception {
        try (S09Fx fx = S09Fx.start("large", LARGE_RC)) {
            byte[] one = "large content one\n".getBytes(StandardCharsets.UTF_8);
            String sha = S09Support.sha1(one);
            Path file = fx.repo.resolve(".hg/largefiles").resolve(sha);
            byte[] damaged = "damaged\n".getBytes(StandardCharsets.UTF_8);
            Files.write(file, damaged);
            for (byte[] wrong : new byte[][] {"wrong".getBytes(StandardCharsets.UTF_8), new byte[0]}) {
                assertThat(putl(fx.port(), sha, wrong).text()).startsWith("1\n");
                assertThat(Files.readAllBytes(file)).isEqualTo(damaged);
            }
            String upper = sha.toUpperCase(java.util.Locale.ROOT);
            assertThat(putl(fx.port(), upper, one).text()).startsWith("1\n");
            assertThat(stat(fx.port(), upper)).isEqualTo("2\n");
            assertThat(Files.readAllBytes(file)).isEqualTo(damaged);
            assertThat(putl(fx.port(), sha, one).text()).isEqualTo("0\n");
            assertThat(Files.readAllBytes(file)).isEqualTo(one);

            String empty = "da39a3ee5e6b4b0d3255bfef95601890afd80709";
            assertThat(putl(fx.port(), empty, new byte[0]).text()).isEqualTo("0\n");
            assertThat(stat(fx.port(), empty)).isEqualTo("0\n");
            assertThat(RawHttp.get(fx.port(), "/?cmd=getlfile&sha=" + empty).text()).isEqualTo("0\n");
            String other = "0123456789012345678901234567890123456789";
            assertThat(putl(fx.port(), other, new byte[0]).text()).startsWith("1\n");
            assertThat(Files.exists(fx.repo.resolve(".hg/largefiles").resolve(other))).isFalse();
        }
    }

    @Test
    void aShareServesLfsFromTheSourceStore() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            Path share = fx.work.resolve("share");
            var o = io.github.search5.hg4j.internal.TestHg.run(fx.work, "--config", "extensions.share=", "share", "-U",
                    fx.repo.toString(), share.toString());
            assertThat(o.rc()).as(o.out()).isZero();
            Files.writeString(share.resolve(".hg/hgrc"), S09Support.LFS_RC);
            try (var hg = io.github.search5.hg4j.api.Hg.open(share);
                    var container = new MiniContainer(S06HttpVectorTest.buildServer(hg,
                            java.util.Map.of("enforce", 1L, "anon", 1L))::service)) {
                String oid = S09Support.oid(NEW);
                String batch = "{\"operation\":\"upload\",\"objects\":[{\"oid\":\"" + oid + "\",\"size\":" + NEW.length + "}]}";
                RawHttp.Response b = RawHttp.send(container.port(), "POST", "/.git/info/lfs/objects/batch",
                        List.<String[]>of(new String[] {"Accept", "application/vnd.git-lfs+json"},
                                new String[] {"Content-Type", "application/vnd.git-lfs+json"}),
                        batch.getBytes(StandardCharsets.UTF_8));
                assertThat(b.status()).isEqualTo(200);
                assertThat(b.text()).contains("\"upload\"");
                assertThat(put(container.port(), oid, NEW).status()).isEqualTo(201);
                assertThat(Files.readAllBytes(S09Support.objectFile(fx.repo, oid))).isEqualTo(NEW);
                assertThat(Files.exists(share.resolve(".hg/store"))).as("share 에는 store 를 만들지 않는다").isFalse();
                assertThat(RawHttp.get(container.port(), "/.hg/lfs/objects/" + oid).body()).isEqualTo(NEW);
            }
        }
    }
}
