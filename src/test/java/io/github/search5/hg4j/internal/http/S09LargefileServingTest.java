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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Implementation tests for the S09 10.2 largefiles commands ({@code statlfile}, {@code getlfile}, {@code putlfile}) over HTTP and SSH: corruption recovery, size limits and the user cache. */
class S09LargefileServingTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlargefiles =\n[format]\nuse-persistent-nodemap = false\n"
            + "[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";
    private static final byte[] ONE = "large content one\n".getBytes(StandardCharsets.UTF_8);
    private static final String ONE_SHA = "7a250537ea5d6e60ef4ee358a60f6232381b9063";

    private static RawHttp.Response stat(int port, String sha) throws Exception {
        return RawHttp.get(port, "/?cmd=statlfile&sha=" + sha);
    }

    private static RawHttp.Response get(int port, String sha) throws Exception {
        return RawHttp.get(port, "/?cmd=getlfile&sha=" + sha);
    }

    private static RawHttp.Response put(int port, String sha, byte[] body) throws Exception {
        return RawHttp.send(port, "POST", "/?cmd=putlfile&sha=" + sha, List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}), body);
    }

    @Test
    void aCorruptLargefileIsReportedAsTwoAndPutRepairsIt() throws Exception {
        try (S09Fx fx = S09Fx.start("large", RC)) {
            Path file = fx.repo.resolve(".hg/largefiles").resolve(ONE_SHA);
            assertThat(stat(fx.port(), ONE_SHA).text()).isEqualTo("0\n");
            Files.writeString(file, "damaged\n");
            assertThat(stat(fx.port(), ONE_SHA).text()).as("D-13").isEqualTo("2\n");
            assertThat(put(fx.port(), ONE_SHA, ONE).text()).isEqualTo("0\n");
            assertThat(Files.readAllBytes(file)).isEqualTo(ONE);
            assertThat(stat(fx.port(), ONE_SHA).text()).isEqualTo("0\n");
            byte[] other = "other content\n".getBytes();
            assertThat(put(fx.port(), ONE_SHA, other).text()).as("맞지 않는 본문").startsWith("1\n");
            assertThat(Files.readAllBytes(file)).as("있던 객체는 그대로").isEqualTo(ONE);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/largefiles")).stream().filter(n -> n.startsWith("tmp")).toList()).isEmpty();
        }
    }

    @Test
    void theSizeLimitFailsPutlfileOverHttpWithoutReadingTheBody() throws Exception {
        HgLimits lim = HgLimits.builder().uploadObjectMaxBytes(10L).build();
        try (S09Fx fx = S09Fx.start("large", RC, lim)) {
            byte[] big = "01234567890".getBytes();
            String sha = S09Support.sha1(big);
            RawHttp.Response r = put(fx.port(), sha, big);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.text()).startsWith("1\n").contains("largefile exceeds the size limit");
            RawHttp.Response declared = S09Support.raw(fx.port(), "POST /?cmd=putlfile&sha=" + sha + " HTTP/1.1\r\nContent-Type: application/mercurial-0.1\r\nContent-Length: 11", null);
            assertThat(declared.status()).isEqualTo(200);
            assertThat(declared.text()).startsWith("1\n").contains("size limit");
            assertThat(Files.exists(fx.repo.resolve(".hg/largefiles").resolve(sha))).isFalse();
            byte[] ok = "0123456789".getBytes();
            assertThat(put(fx.port(), S09Support.sha1(ok), ok).text()).isEqualTo("0\n");
            assertThat(Files.readAllBytes(fx.repo.resolve(".hg/largefiles").resolve(S09Support.sha1(ok)))).isEqualTo(ok);
        }
    }

    /** A {@code putlfile} whose sender drops midway leaves neither an object nor a temporary file, and the server keeps answering. */
    @Test
    void anUploadCutInTheMiddleLeavesNothing() throws Exception {
        try (S09Fx fx = S09Fx.start("large", RC)) {
            byte[] big = new byte[8 << 20];
            new java.util.Random(11).nextBytes(big);
            String sha = S09Support.sha1(big);
            try (java.net.Socket socket = new java.net.Socket("127.0.0.1", fx.port())) {
                var out = socket.getOutputStream();
                out.write(("POST /?cmd=putlfile&sha=" + sha + " HTTP/1.1\r\nHost: x\r\nContent-Type: application/mercurial-0.1\r\n"
                        + "Content-Length: " + big.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.write(big, 0, big.length / 2);
                out.flush();
                socket.shutdownOutput();
                socket.setSoTimeout(30_000);
                socket.getInputStream().readAllBytes(); // blocks until the server finishes processing and closes the connection
            }
            Path store = fx.repo.resolve(".hg/largefiles");
            assertThat(Files.exists(store.resolve(sha))).isFalse();
            assertThat(S09Support.strays(store).stream().filter(n -> n.startsWith("tmp")).toList()).isEmpty();
            assertThat(stat(fx.port(), sha).text()).isEqualTo("2\n");
        }
    }

    private static byte[] ssh(Path repo, HgLimits limits, String stdin) throws Exception {
        OpenOptions o = OpenOptions.defaults();
        if (limits != null) {
            o = o.environment(HgEnvironment.builder().limits(limits).build());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Hg hg = Hg.open(repo, o)) {
            HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(
                    new ByteArrayInputStream(stdin.getBytes(StandardCharsets.ISO_8859_1)), out, new ByteArrayOutputStream(), false);
        }
        return out.toByteArray();
    }

    private static String putSession(String sha, String body) {
        return "putlfile\nsha 40\n" + sha + body.length() + "\n" + body + "0\n";
    }

    @Test
    void theSizeLimitFailsPutlfileOverSsh() throws Exception {
        HgLimits lim = HgLimits.builder().uploadObjectMaxBytes(10L).build();
        try (S09Fx fx = S09Fx.start("large", RC)) {
            Path repo = fx.repo;
            String big = "01234567890";
            String sha = S09Support.sha1(big.getBytes());
            byte[] wrongHash = ssh(repo, null, putSession("0000000000000000000000000000000000000000", "abc"));
            byte[] over = ssh(repo, lim, putSession(sha, big));
            assertThat(new String(over, StandardCharsets.ISO_8859_1)).as("해시가 틀린 때와 같은 실패 모양").isEqualTo(new String(wrongHash, StandardCharsets.ISO_8859_1));
            assertThat(Files.exists(repo.resolve(".hg/largefiles").resolve(sha))).isFalse();
            // The chunks together exceed the limit (two chunks)
            String two = "6\n012345" + "5\n67890";
            byte[] chunks = ssh(repo, lim, "putlfile\nsha 40\n" + sha + two + "0\n");
            assertThat(new String(chunks, StandardCharsets.ISO_8859_1)).isEqualTo(new String(wrongHash, StandardCharsets.ISO_8859_1));
            assertThat(Files.exists(repo.resolve(".hg/largefiles").resolve(sha))).isFalse();
            assertThat(S09Support.strays(repo.resolve(".hg/largefiles")).stream().filter(n -> n.startsWith("tmp")).toList()).isEmpty();
            String ok = "0123456789";
            byte[] good = ssh(repo, lim, putSession(S09Support.sha1(ok.getBytes()), ok));
            assertThat(new String(good, StandardCharsets.ISO_8859_1)).endsWith("1\n0");
            assertThat(Files.readString(repo.resolve(".hg/largefiles").resolve(S09Support.sha1(ok.getBytes())))).isEqualTo(ok);
        }
    }

    @Test
    void theUserCacheIsUsedOnlyWhenItsPathIsGivenAndNeverLinkedByReads() throws Exception {
        byte[] content = "only in the cache\n".getBytes();
        String sha = S09Support.sha1(content);
        try (S09Fx fx = S09Fx.start("large", RC)) {
            Path cached = fx.work.resolve("usercache").resolve(sha);
            Files.createDirectories(cached.getParent());
            Files.write(cached, content);
            assertThat(stat(fx.port(), sha).text()).as("경로를 명시하지 않으면 캐시를 보지 않는다(D-14)").isEqualTo("2\n");
        }
        try (S09Fx fx = S09Fx.start("large", RC + "[largefiles]\nusercache = {usercache}\n")) {
            Path cached = fx.work.resolve("usercache").resolve(sha);
            Files.createDirectories(cached.getParent());
            Files.write(cached, content);
            String before = S06Scenes.stateHash(fx.repo);
            assertThat(stat(fx.port(), sha).text()).isEqualTo("0\n");
            RawHttp.Response g = get(fx.port(), sha);
            assertThat(g.status()).isEqualTo(200);
            assertThat(g.text()).isEqualTo(content.length + "\n" + new String(content, StandardCharsets.UTF_8));
            assertThat(S06Scenes.stateHash(fx.repo)).as("읽기는 저장소에 링크하지 않는다").isEqualTo(before);
            assertThat(Files.exists(fx.repo.resolve(".hg/largefiles").resolve(sha))).isFalse();
            Files.writeString(cached, "damaged\n");
            assertThat(stat(fx.port(), sha).text()).as("캐시의 손상 객체").isEqualTo("2\n");
        }
    }
}
