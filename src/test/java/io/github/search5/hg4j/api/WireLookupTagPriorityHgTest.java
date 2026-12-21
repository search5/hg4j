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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.OpenOptions;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S11 R-2 to R-5, S05 W-14: when a tag name is the same text as a revision number, node, prefix or reserved name, compares the answer
 * of wire {@code lookup} with {@code serve --stdio} of hg 7.2 and Rust 7.2.4.
 */
class WireLookupTagPriorityHgTest {

    private static String hg(String bin, Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.runWith(bin, dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    private static byte[] serve(String bin, Path dir, byte[] in) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec \"$0\" -R \"$1\" serve --stdio", bin, dir.toString());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("LC_ALL", "C");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(in);
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        assertThat(p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        return out;
    }

    @Test
    void 태그_이름이_번호나_접두와_겹칠_때의_lookup_이_hg_와_같다(@TempDir Path dir) throws Exception {
        List<String> bins = new ArrayList<>();
        if (TestHg.available()) {
            bins.add("/usr/bin/hg");
        }
        if (TestHg.rustAvailable()) {
            bins.add(TestHg.RUST);
        }
        assumeTrue(!bins.isEmpty(), "hg 없음");
        String first = bins.get(0);
        hg(first, dir, "init", ".");
        for (int i = 0; i < 4; i++) {
            Files.writeString(dir.resolve("f" + i), i + "\n");
            hg(first, dir, "commit", "-A", "-m", "f" + i, "-u", "t", "-d", "0 0");
        }
        String n0 = hg(first, dir, "log", "-r", "0", "-T", "{node}");
        String n3 = hg(first, dir, "log", "-r", "3", "-T", "{node}");
        List<String> names = List.of(n3.substring(0, 6), "2", n3, "-1", "tip", "null", ".", "99", "-50", "pinned");
        StringBuilder local = new StringBuilder();
        for (String name : names) {
            local.append(n0).append(' ').append(name).append('\n');
        }
        Files.writeString(dir.resolve(".hg/localtags"), local);
        List<String> probes = new ArrayList<>(names);
        probes.addAll(List.of("0", "3", "4", "-4", "-5", n3.substring(0, 12), "x" + n3.substring(0, 12), "nosuch",
                "x", "x" + n3, "x" + n3.substring(0, 6).toUpperCase(java.util.Locale.ROOT), "x000000", "xg", "xx4"));

        List<String> diffs = new ArrayList<>();
        try (Hg h = Hg.open(dir, OpenOptions.defaults())) {
            HgSshServer server = HgSshServer.builder(h, HgServerPolicy.defaults()).build();
            for (String bin : bins) {
                for (String p : probes) {
                    byte[] in = ("lookup\nkey " + p.length() + "\n" + p + "heads\n").getBytes(StandardCharsets.US_ASCII);
                    String want = new String(serve(bin, dir, in), StandardCharsets.ISO_8859_1);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    server.handle(new ByteArrayInputStream(in), out, new ByteArrayOutputStream(), false);
                    String got = out.toString(StandardCharsets.ISO_8859_1);
                    if (!want.equals(got)) {
                        diffs.add(bin + " " + p + "\n  hg: " + want.replace("\n", "\\n") + "\n  우리: " + got.replace("\n", "\\n"));
                    }
                }
            }
        }
        assertThat(diffs).isEmpty();
        // S05 W-14b to W-14f (intentional difference): a prefix 'x' that matches only a secret changeset gets the same answer as a nonexistent name
        hg(first, dir, "phase", "--force", "--secret", "-r", "3");
        String secretPrefix = "x" + n3.substring(0, 12);
        try (Hg h = Hg.open(dir, OpenOptions.defaults())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HgSshServer.builder(h, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(
                    ("lookup\nkey " + secretPrefix.length() + "\n" + secretPrefix).getBytes(StandardCharsets.US_ASCII)), out,
                    new ByteArrayOutputStream(), false);
            assertThat(out.toString(StandardCharsets.ISO_8859_1)).contains("0 unknown revision '" + secretPrefix + "'");
        }
    }
}
