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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.api.RemoteFixtures;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S11 R-5a, S10 B-67: compares the wire {@code lookup} answers (SSH and HTTP) for a hidden revision, queried by an {@code x}-prefixed and a plain prefix, with those of real hg. */
@Tag("serial")
class HiddenLookupHgTest {
    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static String stdio(Path dir, byte[] in) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio", dir.toString());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(in);
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        return new String(out, StandardCharsets.ISO_8859_1);
    }

    private static String http(int port, String key) throws Exception {
        RawHttp.Response r = RawHttp.send(port, "GET", "/?cmd=lookup&key=" + key, List.<String[]>of(), new byte[0]);
        return r.status() + " " + new String(r.body(), StandardCharsets.ISO_8859_1);
    }

    @Test
    void 감춘_개정의_lookup_이_hg_와_같다(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        hg(dir, "init", ".");
        Files.writeString(dir.resolve(".hg/hgrc"), "[experimental]\nevolution = all\n");
        List<String> nodes = new ArrayList<>();
        for (String name : List.of("root", "old", "new")) {
            if (name.equals("new")) {
                hg(dir, "update", "-q", "-r", nodes.get(0));
            }
            Files.writeString(dir.resolve(name), name + "\n");
            hg(dir, "commit", "-q", "-A", "-m", name, "-u", "t", "-d", "0 0");
            nodes.add(hg(dir, "log", "-r", ".", "-T", "{node}"));
        }
        hg(dir, "debugobsolete", "-d", "0 0", nodes.get(1), nodes.get(2));
        String old = nodes.get(1);
        List<String> probes = List.of("x" + old.substring(0, 12), old.substring(0, 12), old, "x" + old, "1");

        ProcessBuilder pb = new ProcessBuilder(RemoteFixtures.tethered(List.of("/usr/bin/hg", "serve", "-R", dir.toString(), "-p", "0",
                "--print-url", "-a", "127.0.0.1")));
        pb.environment().putAll(Map.of("HGRCPATH", "/dev/null", "HGPLAIN", "1", "LC_ALL", "C"));
        Process served = pb.redirectErrorStream(true).start();
        List<String> diffs = new ArrayList<>();
        try (Hg h = Hg.open(dir);
                MiniContainer ours = new MiniContainer(S06HttpVectorTest.buildServer(h, Map.of("enforce", 1L, "anon", 1L))::service)) {
            int theirs = RemoteFixtures.printedPort(served);
            HgSshServer ssh = HgSshServer.builder(h, HgServerPolicy.defaults()).build();
            for (String p : probes) {
                byte[] in = ("lookup\nkey " + p.length() + "\n" + p).getBytes(StandardCharsets.US_ASCII);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ssh.handle(new ByteArrayInputStream(in), out, new ByteArrayOutputStream(), false);
                compare(diffs, "ssh " + p, stdio(dir, in), out.toString(StandardCharsets.ISO_8859_1));
                compare(diffs, "http " + p, http(theirs, p), http(ours.port(), p));
            }
        } finally {
            RemoteFixtures.stopTethered(served);
        }
        assertThat(diffs).isEmpty();
    }

    private static void compare(List<String> diffs, String what, String want, String got) {
        if (!want.equals(got)) {
            diffs.add(what + "\n  hg: " + want.replace("\n", "\\n") + "\n  우리: " + got.replace("\n", "\\n"));
        }
    }
}
