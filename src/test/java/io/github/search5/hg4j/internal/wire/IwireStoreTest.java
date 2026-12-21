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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vectors.SafeFiles;

/** S05 W-29b (stream of a shared repository), W-29c (getbundle of a censored repository), S06 T-54g (lock failure during an SSH push), T-47a. */
class IwireStoreTest {
    private static final String Z = "0".repeat(40);

    private static void hg(Path repo, String... a) throws Exception {
        List<String> args = new ArrayList<>(List.of("-R", repo.toString()));
        args.addAll(List.of(a));
        TestHg.Out o = TestHg.run(repo, args.toArray(String[]::new));
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static Path source(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        Files.writeString(src.resolve("f"), "first secret\n".repeat(5));
        hg(src, "ci", "-qAm", "c1", "-u", "t", "-d", "1 0");
        Files.writeString(src.resolve("f"), "second\n".repeat(5));
        hg(src, "ci", "-qm", "c2", "-u", "t", "-d", "2 0");
        return src;
    }

    private static String call(Path repo, String cmd, String... kv) throws Exception {
        WireRequest r = WireRequest.of(cmd, WireRequest.Transport.HTTP);
        for (int i = 0; i < kv.length; i += 2) {
            r.arg(kv[i], kv[i + 1].getBytes(StandardCharsets.ISO_8859_1));
        }
        try (WireResponse resp = new WireServer(OpenRepo.open(repo, HgEnvironment.builder().build()), new WireOptions()).execute(r)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            resp.writeTo(b);
            return resp.kind() + ":" + b.toString(StandardCharsets.ISO_8859_1);
        }
    }

    private static String bundleCaps(String lines) {
        return "HG20,bundle2=" + URLEncoder.encode("HG20\n" + lines, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Test
    void aShareServesTheStreamOfTheSourceStore() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-share-");
        try {
            Path src = source(dir);
            hg(src, "bookmark", "-r", "0", "bm");
            for (String[] opt : new String[][] {{"plain"}, {"marks", "-B"}}) {
                Path dst = dir.resolve(opt[0]);
                List<String> args = new ArrayList<>(List.of("--config", "extensions.share=", "share", "-q", "-U"));
                if (opt.length > 1) {
                    args.add(opt[1]);
                }
                args.add(src.toString());
                args.add(dst.toString());
                assertThat(TestHg.run(dir, args.toArray(String[]::new)).rc()).isZero();
                assertThat(call(dst, "capabilities")).isEqualTo(call(src, "capabilities")).contains("streamreqs").contains("stream%3Dv2");
                assertThat(call(dst, "stream_out")).isEqualTo(call(src, "stream_out")).startsWith("RAWSTREAM:0\n");
                String[] req = {"bundlecaps", bundleCaps("stream=v2"), "stream", "1", "common", Z, "cg", "0"};
                assertThat(call(dst, "getbundle", req)).isEqualTo(call(src, "getbundle", req)).contains("STREAM2");
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** W-29b: a share of a repository with markers, and a {@code -B} share, answer the same as real hg {@code serve --stdio}. */
    @Test
    void aShareWithMarkersAndSharedBookmarksAnswersAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-share2-");
        try {
            Path src = source(dir);
            hg(src, "bookmark", "-r", "0", "bm");
            hg(src, "--config", "experimental.evolution=all", "debugobsolete", "1".repeat(40));
            for (String[] opt : new String[][] {{"plain"}, {"marks", "-B"}}) {
                Path dst = dir.resolve(opt[0]);
                List<String> args = new ArrayList<>(List.of("--config", "extensions.share=", "share", "-q", "-U"));
                if (opt.length > 1) {
                    args.add(opt[1]);
                }
                args.add(src.toString());
                args.add(dst.toString());
                assertThat(TestHg.run(dir, args.toArray(String[]::new)).rc()).isZero();
                for (String ns : new String[] {"bookmarks", "phases"}) { // obsolete is empty on a default server where the exchange switch (evolutionExchange) is off, so it is not compared (D-11)
                    String in = "listkeys\nnamespace " + ns.length() + "\n" + ns;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (Hg h = Hg.open(dst, OpenOptions.defaults())) {
                        HgSshServer.builder(h, HgServerPolicy.defaults()).build().handle(
                                new ByteArrayInputStream(in.getBytes(StandardCharsets.US_ASCII)), out, new ByteArrayOutputStream(), false);
                    }
                    ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec /usr/bin/hg -R \"$0\" serve --stdio",
                            dst.toString());
                    pb.environment().put("HGRCPATH", Files.writeString(dir.resolve("share.rc"), "[extensions]\nshare =\n").toString());
                    pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                    Process p = pb.start();
                    p.getOutputStream().write(in.getBytes(StandardCharsets.US_ASCII));
                    p.getOutputStream().close();
                    String real = new String(p.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                    p.waitFor();
                    assertThat(out.toString(StandardCharsets.ISO_8859_1)).as(opt[0] + " " + ns).isEqualTo(real);
                }
                assertThat(call(dst, "stream_out")).as(opt[0]).isEqualTo(call(src, "stream_out"));
                String[] req = {"bundlecaps", bundleCaps("stream=v2"), "stream", "1", "common", Z, "cg", "0"};
                assertThat(call(dst, "getbundle", req)).as(opt[0]).isEqualTo(call(src, "getbundle", req));
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** First entry of the file section of a changegroup. */
    private static byte[] firstFileEntry(byte[] cg) {
        ByteBuffer in = ByteBuffer.wrap(cg);
        for (int groups = 0; groups < 2; groups++) {
            int len;
            while ((len = in.getInt()) != 0) {
                in.position(in.position() + len - 4);
            }
        }
        int name = in.getInt();
        in.position(in.position() + name - 4);
        byte[] entry = new byte[in.getInt() - 4];
        in.get(entry);
        return entry;
    }

    @Test
    void aPeerWithoutVersion03GetsTheCensorTombstone() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-censor-");
        try {
            Path src = source(dir);
            hg(src, "--config", "extensions.censor=", "censor", "-r", "0", "-t", "gone", "f");
            String head = TestHg.run(src, "-R", src.toString(), "log", "-r", "tip", "-T", "{node}").out().trim();
            for (String versions : new String[] {"01%2C02", "01"}) {
                String answer = call(src, "getbundle", "bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D" + versions, "common", Z,
                        "heads", head);
                assertThat(answer).startsWith("STREAM:");
                byte[] body = answer.substring(7).getBytes(StandardCharsets.ISO_8859_1);
                BundleReader r = BundleReader.open(new ByteArrayInputStream(body, 0, body.length), ExchangeLimits.defaults());
                Part p = r.nextPart();
                assertThat(p.kind()).isEqualTo("changegroup");
                byte[] e = firstFileEntry(p.payload().readAllBytes());
                boolean v2 = versions.length() > 2;
                int header = v2 ? 100 : 80;
                if (v2) {
                    assertThat(java.util.Arrays.copyOfRange(e, 60, 80)).isEqualTo(new byte[20]);
                }
                ByteBuffer hunk = ByteBuffer.wrap(e, header, e.length - header);
                assertThat(hunk.getInt()).isZero();
                assertThat(hunk.getInt()).isZero();
                assertThat(hunk.getInt()).isEqualTo(e.length - header - 12);
                assertThat(new String(e, header + 12, e.length - header - 12, StandardCharsets.UTF_8)).contains("censored: gone")
                        .doesNotContain("first secret");
            }
            String old = call(src, "getbundle", "common", Z, "heads", head);
            assertThat(old).startsWith("STREAM:").doesNotContain("first secret");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    @Timeout(60)
    void anSshPushThatCannotLockIsRefusedWithoutServerDetails() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-lock-");
        try {
            Path src = source(dir);
            Path b1 = dir.resolve("two.hg");
            hg(src, "bundle", "-q", "-a", "-t", "none-v1", b1.toString());
            Path b2 = dir.resolve("one.hg");
            hg(src, "bundle", "-q", "-a", "-t", "none-v2", b2.toString());
            for (Path bundle : new Path[] {b1, b2}) {
                Path dst = dir.resolve("dst-" + bundle.getFileName());
                assertThat(TestHg.run(dir, "init", dst.toString()).rc()).isZero();
                Files.writeString(dst.resolve(".hg/hgrc"), "[ui]\ntimeout = 1\n");
                String owner = java.net.InetAddress.getLocalHost().getHostName() + ":" + ProcessHandle.current().pid();
                Files.createSymbolicLink(dst.resolve(".hg/store/lock"), Path.of(owner));
                byte[] body = Files.readAllBytes(bundle);
                ByteArrayOutputStream in = new ByteArrayOutputStream();
                in.writeBytes(("unbundle\nheads 10\n666f726365" + body.length + "\n").getBytes(StandardCharsets.US_ASCII));
                in.writeBytes(body);
                in.writeBytes("0\n".getBytes(StandardCharsets.US_ASCII));
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                try (Hg hg = Hg.open(dst, OpenOptions.defaults())) {
                    HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(in.toByteArray()), out,
                            err, false);
                }
                String all = out.toString(StandardCharsets.ISO_8859_1) + err.toString(StandardCharsets.UTF_8);
                assertThat(all).contains("lock").doesNotContain(dst.toString()).doesNotContain(owner);
                assertThat(Files.exists(dst.resolve(".hg/store/00changelog.i"))).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** T-47a: for the same name given inside {@code *} and inside {@code batch} over SSH, the later one wins. */
    @Test
    void theLaterOfTwoSameNamedArgumentsWins() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("iwire-dup-");
        try {
            Path src = source(dir);
            String[] n = TestHg.run(src, "-R", src.toString(), "log", "-r", "0:1", "-T", "{node} ").out().trim().split(" ");
            String batch = call(src, "batch", "cmds", "lookup key=0,key=1");
            assertThat(batch).contains(n[1]).doesNotContain(n[0]);
            String caps = "HG20,bundle2=HG20%0Achangegroup%3D02";
            String in = "getbundle\n* 4\nbundlecaps " + caps.length() + "\n" + caps + "common 40\n" + Z + "heads 40\n" + n[0]
                    + "heads 40\n" + n[1];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (Hg hg = Hg.open(src, OpenOptions.defaults())) {
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(
                        new ByteArrayInputStream(in.getBytes(StandardCharsets.US_ASCII)), out, new ByteArrayOutputStream(), false);
            }
            BundleReader r = BundleReader.open(new ByteArrayInputStream(out.toByteArray()), ExchangeLimits.defaults());
            Part p = r.nextPart();
            ByteBuffer cg = ByteBuffer.wrap(p.payload().readAllBytes());
            int entries = 0;
            int len;
            while ((len = cg.getInt()) != 0) {
                cg.position(cg.position() + len - 4);
                entries++;
            }
            assertThat(entries).isEqualTo(2);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
