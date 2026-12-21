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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.ssh.SshBridge;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Large inputs and memory (S06 T-67, section 9; JVM {@code -Xmx256m}): a real hg client clones, over HTTP and SSH, a repository containing a file of about 282 MiB (256 chunks) and pushes a large
 * revision, and the server streams responses and bodies instead of collecting them in the heap. A very long SSH command line (300 MiB) is kept only up to a fixed limit and the rest is discarded.
 */
@Tag("heavy")
class S06HeavyTest {
    private static final int MIB = 256;

    private static byte[] pattern(int i) {
        return String.format("%08d line of a big revision\n", i).repeat(36158).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void writeBig(Path file, int mib, int changeAt) throws Exception {
        try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(file), 1 << 16)) {
            for (int i = 0; i < mib; i++) {
                o.write(pattern(i == changeAt ? i + 100000 : i));
            }
        }
    }

    private static void ok(S06Scenes.Run r, String what) {
        assertThat(r.code()).as(what + "\n" + r.out() + r.err()).isZero();
    }

    @Test
    void cloneAndPushOfA256MiBFileOverHttpAndSshWithBoundedServerHeap() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("s06-heavy");
        try {
            Path repo = dir.resolve("repo");
            ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("init", repo.toString(), "--config", "format.use-persistent-nodemap=false"), 120), "init");
            Path big = repo.resolve("big");
            writeBig(big, MIB, -1);
            ok(S06Scenes.hg(S06Scenes.HG, dir, repo, List.of("-R", repo.toString(), "ci", "-qAm", "big", "-d", "0 0", big.toString()), 600),
                    "commit");
            Files.writeString(repo.resolve(".hg/hgrc"), ServerFixture.BASE_RC, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Files.delete(big);
            try (Hg hg = Hg.open(repo)) {
                try (MiniContainer c = new MiniContainer(S06HttpVectorTest.servletFor(hg, Map.of("anon", 1L, "enforce", 1L)))) {
                    String url = "http://127.0.0.1:" + c.port() + "/";
                    Path clone = dir.resolve("clone-http");
                    ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("clone", "-U", url, clone.toString(), "--config", "format.use-persistent-nodemap=false"),
                            900), "http clone");
                    ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", clone.toString(), "update", "-q", "tip"), 600), "update");
                    writeBigAppend(clone.resolve("big"));
                    ok(S06Scenes.hg(S06Scenes.HG, dir, clone, List.of("-R", clone.toString(), "ci", "-qm", "two", "-d", "1 0"), 600), "commit two");
                    ok(S06Scenes.hg(S06Scenes.HG, dir, clone, List.of("-R", clone.toString(), "push", url), 900), "http push");
                    assertThat(c.servletFailures).isEmpty();
                }
                S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", repo.toString(), "log", "-T", "{rev}:{phase} "), 120);
                assertThat(log.out().trim()).isEqualTo("1:public 0:public");
                try (SshBridge b = new SshBridge(hg, Map.of(), dir, true)) {
                    Path clone = dir.resolve("clone-ssh");
                    List<String> ssh = List.of("--config", "ui.ssh=" + b.uiSsh(), "--config", "ui.remotecmd=hg");
                    List<String> a = new java.util.ArrayList<>(List.of("clone", "-U", "ssh://u@h/repo", clone.toString()));
                    a.addAll(ssh);
                    a.addAll(List.of("--config", "format.use-persistent-nodemap=false"));
                    ok(S06Scenes.hg(S06Scenes.HG, dir, dir, a, 900), "ssh clone");
                    ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", clone.toString(), "update", "-q", "tip"), 600), "update");
                    writeBigAppend(clone.resolve("big"));
                    ok(S06Scenes.hg(S06Scenes.HG, dir, clone, List.of("-R", clone.toString(), "ci", "-qm", "three", "-d", "2 0"), 600), "commit three");
                    List<String> p = new java.util.ArrayList<>(List.of("-R", clone.toString(), "push", "ssh://u@h/repo"));
                    p.addAll(ssh);
                    ok(S06Scenes.hg(S06Scenes.HG, dir, clone, p, 900), "ssh push");
                    assertThat(b.failures).isEmpty();
                }
            }
            S06Scenes.Run log = S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", repo.toString(), "log", "-T", "{rev} "), 120);
            assertThat(log.out().trim()).isEqualTo("2 1 0");
            ok(S06Scenes.hg(S06Scenes.HG, dir, dir, List.of("-R", repo.toString(), "verify", "-q"), 900), "verify");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static void writeBigAppend(Path file) throws Exception {
        Files.writeString(file, "one more line at the end\n", StandardOpenOption.APPEND);
    }

    @Test
    void aHugeSshCommandLineKeepsOnlyAFixedPrefix() throws Exception {
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        try (Hg hg = Hg.open(repo)) {
            long bytes = 300L * 1024 * 1024;
            InputStream in = new InputStream() {
                long sent;
                final byte[] tail = "\nheads\n".getBytes(StandardCharsets.ISO_8859_1);
                int t;

                @Override
                public int read() {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    if (sent < bytes) {
                        int n = (int) Math.min(len, bytes - sent);
                        java.util.Arrays.fill(b, off, off + n, (byte) 'x');
                        sent += n;
                        return n;
                    }
                    if (t >= tail.length) {
                        return -1;
                    }
                    int n = Math.min(len, tail.length - t);
                    System.arraycopy(tail, t, b, off, n);
                    t += n;
                    return n;
                }
            };
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(in, out, null, false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1))
                    .isEqualTo("0\n82\nbad81ee0f28c44af83e0a2de782d0e667afbcfd7 b6ff8ee0391d469b7f2d52e5314f6f413b0c6ab8\n");
        } finally {
            SafeFiles.deleteTree(repo.getParent());
        }
    }

    @Test
    void thirtyTwoMiBOfHttpArgumentsFitInTheHeap() throws Exception {
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        try (Hg hg = Hg.open(repo); MiniContainer c = new MiniContainer(S06HttpVectorTest.servletFor(hg, Map.of("anon", 1L, "enforce", 1L)))) {
            String node = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";
            int count = (int) ((32L * 1024 * 1024 - 64) / (node.length() + 1));
            StringBuilder sb = new StringBuilder("nodes=");
            for (int i = 0; i < count; i++) {
                sb.append(i == 0 ? "" : "+").append(node);
            }
            byte[] body = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
            assertThat(body.length).isLessThan(32 * 1024 * 1024);
            RawHttp.Response r = RawHttp.send(c.port(), "POST", "/?cmd=known",
                    Fakes.headers("X-HgArgs-Post", String.valueOf(body.length)), body);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body()).hasSize(count);
        } finally {
            SafeFiles.deleteTree(repo.getParent());
        }
    }
}
