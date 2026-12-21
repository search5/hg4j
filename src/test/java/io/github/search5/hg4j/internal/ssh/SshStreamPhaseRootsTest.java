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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.WireCanon;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The {@code phaseroots} entry of a bundle2 stream (STREAM2) from a non-publishing server ({@code
 * phases.publish=false}) (V09). Real hg 7.2 and Rust 7.2.4 include a {@code phaseroots} entry in the stream of a
 * non-publishing repository that has drafts, and a publishing server (with no drafts) does not. The same getbundle
 * request is sent to real hg and to this server on the same repository, and the canonical form (entry names and content
 * hashes) must be the same.
 */
@Tag("serial")
class SshStreamPhaseRootsTest {
    private static final String CAPS = "HG20,bundle2=HG20%0Abookmarks%0Achangegroup%3D01%2C02%2C03%0Acheckheads%3Drelated%0Adelta-compression%3Dnone%2Czlib%2Czstd%0A"
            + "digests%3Dmd5%2Csha1%2Csha512%0Aerror%3Dabort%2Cunsupportedcontent%2Cpushraced%2Cpushkey%0Ahgtagsfnodes%0Alistkeys%0Aphases%3Dheads%0Apushkey%0A"
            + "remote-changegroup%3Dhttp%2Chttps%0Astream%3Dv2";

    private static String frame(String name, String value) {
        return name + " " + value.length() + "\n" + value;
    }

    private static byte[] real(String hgBinary, Path repo, String input) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec \"$0\" -R \"$1\" serve --stdio", hgBinary, repo.toString());
        pb.environment().put("HGRCPATH", "/dev/null");
        pb.environment().put("HGPLAIN", "1");
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process p = pb.start();
        p.getOutputStream().write(input.getBytes(StandardCharsets.ISO_8859_1));
        p.getOutputStream().close();
        byte[] o = p.getInputStream().readAllBytes();
        p.waitFor(60, TimeUnit.SECONDS);
        return o;
    }

    private static byte[] ours(Path repo, String input) throws Exception {
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(input.getBytes(StandardCharsets.ISO_8859_1)), out,
                    new ByteArrayOutputStream(), false);
            return out.toByteArray();
        }
    }

    private static List<String> stream2Entries(byte[] bundle) throws Exception {
        List<String> out = new ArrayList<>();
        for (String l : WireCanon.bundle(bundle)) {
            out.add(l);
        }
        return out;
    }

    private void check(boolean publishing) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("v09s");
        try {
            TestHg.run(work, "init", "r");
            Path r = work.resolve("r");
            Files.writeString(r.resolve("a"), "a\n");
            TestHg.run(r, "add", "a");
            TestHg.run(r, "commit", "-m", "c1", "-d", "0 0");
            Files.writeString(r.resolve("a"), "a\nb\n");
            TestHg.run(r, "commit", "-m", "c2", "-d", "1 0");
            String head = TestHg.run(r, "log", "-r", "tip", "-T", "{node}").out().trim();
            Files.writeString(r.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n" + (publishing ? "" : "[phases]\npublish = False\n"));
            String input = "getbundle\n* 7\n" + frame("bookmarks", "1") + frame("bundlecaps", CAPS) + frame("cg", "0") + frame("common", "0".repeat(40))
                    + frame("heads", head) + frame("listkeys", "bookmarks") + frame("stream", "1");
            List<String> mine = stream2Entries(ours(r, input));
            boolean hasRoots = mine.stream().anyMatch(l -> l.contains(java.util.HexFormat.of().formatHex("phaseroots".getBytes(StandardCharsets.US_ASCII))));
            assertThat(hasRoots).as("phaseroots 항목(게시 서버=" + publishing + ")").isEqualTo(!publishing);
            assertThat(mine).isEqualTo(stream2Entries(real("/usr/bin/hg", r, input)));
            if (TestHg.rustAvailable()) {
                assertThat(mine).isEqualTo(stream2Entries(real(TestHg.RUST, r, input)));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aNonPublishingServerSendsPhaseRootsLikeHg() throws Exception {
        check(false);
    }

    @Test
    void aPublishingServerSendsNone() throws Exception {
        check(true);
    }
}
