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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.BundleSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.Json;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Recorded expectations of S04 E-55 and E-55a-c ({@code vectors/S04/phaseroots.*}, 18 scenes): the {@code phaseroots}
 * entry of a stream bundle file (its condition, order, bytes, {@code filecount} and {@code bytecount}), rejection for a
 * repository that contains secret changesets, the phases after real hg receives the file, and the same rules when the
 * same repository is exported by SSH and by HTTP stream clone.
 */
@Tag("serial")
class StreamPhaseRootsVectorTest {
    private record Item(char kind, String name, byte[] data) {}

    private record Parsed(Map<String, String> params, List<Item> items) {}

    private static long uvarint(InputStream in) throws IOException {
        long r = 0;
        for (int shift = 0;; shift += 7) {
            int b = in.read();
            r |= (long) (b & 127) << shift;
            if (b < 128) {
                return r;
            }
        }
    }

    private static Parsed parse(byte[] file) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(file));
        assertThat(new String(in.readNBytes(4), StandardCharsets.US_ASCII)).isEqualTo("HG20");
        in.skipNBytes(in.readInt());
        DataInputStream h = new DataInputStream(new ByteArrayInputStream(in.readNBytes(in.readInt())));
        assertThat(new String(h.readNBytes(h.read()), StandardCharsets.US_ASCII)).isEqualToIgnoringCase("stream2");
        h.readInt();
        int mandatory = h.read();
        int count = mandatory + h.read();
        int[][] sizes = new int[count][];
        for (int i = 0; i < count; i++) {
            sizes[i] = new int[] {h.read(), h.read()};
        }
        Map<String, String> params = new LinkedHashMap<>();
        for (int[] s : sizes) {
            String k = new String(h.readNBytes(s[0]), StandardCharsets.US_ASCII);
            params.put(k, new String(h.readNBytes(s[1]), StandardCharsets.US_ASCII));
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int c = in.readInt(); c != 0; c = in.readInt()) {
            body.write(in.readNBytes(c));
        }
        InputStream b = new ByteArrayInputStream(body.toByteArray());
        List<Item> items = new ArrayList<>();
        for (int k = b.read(); k >= 0; k = b.read()) {
            int nl = (int) uvarint(b);
            int dl = (int) uvarint(b);
            String name = new String(b.readNBytes(nl), StandardCharsets.UTF_8);
            items.add(new Item((char) k, name, b.readNBytes(dl)));
        }
        return new Parsed(params, items);
    }

    private static Map<String, Map<String, Object>> cases() throws IOException {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (Map.Entry<String, Object> e : Json.map(Vectors.json("S04", "phaseroots.json")).entrySet()) {
            out.put(e.getKey(), Json.map(e.getValue()));
        }
        return out;
    }

    private static RepoBundle repos() throws IOException {
        return Vectors.bundle("S04", "phaseroots-repos.tar.xz");
    }

    private static String phasesOf(Path repo) throws Exception {
        TestHg.Out o = TestHg.run(repo, "log", "--hidden", "-r", "all()", "-T", "{phase} ");
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out().trim();
    }

    private static String rootsOf(Path repo) throws IOException {
        Path p = repo.resolve(".hg/store/phaseroots");
        return Files.exists(p) ? Files.readString(p, StandardCharsets.ISO_8859_1) : null;
    }

    private static String joined(Object list) {
        return String.join(" ", Json.list(list).stream().map(Json::str).toList());
    }

    private static byte[] bundle(Path repo, Path out) throws Exception {
        try (Hg h = Hg.open(repo)) {
            h.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2;stream=v2")).setAll(true).call();
        }
        return Files.readAllBytes(out);
    }

    @Test
    void bundleFilesCarryPhaseRootsLikeHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Map<String, Object>> e : cases().entrySet()) {
            total++;
            String name = e.getKey();
            Map<String, Object> want = e.getValue();
            Path work = repos().freshCopy(name);
            try {
                Path repo = work.resolve(name);
                Path out = work.resolve("s.hg");
                if (want.containsKey("refused")) {
                    assertThatThrownBy(() -> bundle(repo, out)).as(name).isInstanceOf(HgRejectedException.class)
                            .extracting(x -> ((HgRejectedException) x).kind()).isEqualTo(HgErrorKind.SECRET);
                    assertThat(Files.list(work).map(p -> p.getFileName().toString()).toList()).as(name).containsExactly(name);
                    ByteArrayOutputStream sink = new ByteArrayOutputStream();
                    try (Hg h = Hg.open(repo)) {
                        assertThatThrownBy(() -> h.bundle().setSink(sink).setSpec(BundleSpec.parse("none-v2;stream=v2"))
                                .setAll(true).call()).isInstanceOf(HgRejectedException.class);
                    }
                    assertThat(sink.size()).as(name).isZero();
                    continue;
                }
                Parsed p = parse(bundle(repo, out));
                List<String> got = p.items().stream().filter(i -> i.kind() == 's').map(i -> i.name() + ":" + i.data().length).toList();
                List<String> expected = Json.list(want.get("entries")).stream().map(Json::list)
                        .filter(x -> Json.str(x.get(0)).equals("s")).map(x -> Json.str(x.get(1)) + ":" + ((Number) x.get(2)).intValue()).toList();
                assertThat(got).as(name).isEqualTo(expected);
                assertThat(p.params().get("filecount")).as(name).isEqualTo(Integer.toString(p.items().size()));
                assertThat(p.params().get("bytecount")).as(name)
                        .isEqualTo(Long.toString(p.items().stream().mapToLong(i -> i.data().length).sum()));
                String roots = p.items().stream().filter(i -> i.name().equals("phaseroots"))
                        .map(i -> new String(i.data(), StandardCharsets.ISO_8859_1)).findFirst().orElse(null);
                assertThat(roots).as(name).isEqualTo(want.get("phaseroots"));

                // After real hg has received it.
                Path hgDst = work.resolve("hgdst");
                TestHg.run(work, "init", "hgdst");
                TestHg.Out u = TestHg.run(hgDst, "unbundle", "-q", out.toString());
                assertThat(u.rc()).as(name + " " + u.out()).isZero();
                assertThat(phasesOf(hgDst)).as(name).isEqualTo(joined(want.get("received_phases")));
                assertThat(rootsOf(hgDst)).as(name).isEqualTo(want.get("received_phaseroots"));

            } catch (AssertionError x) {
                failures.add(name + ": " + x.getMessage());
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
        System.out.println("S04 phaseroots: " + (total - failures.size()) + " / " + total);
        assertThat(total).isEqualTo(18);
        assertThat(failures).isEmpty();
    }

    /**
     * Receiving the same repository by stream clone (SSH, HTTP) gives the same phases as unbundling the file, and in
     * the rejection scenes the secret changesets are not sent.
     */
    @Test
    void wireStreamClonesFollowTheSameRule() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, Map<String, Object>> e : cases().entrySet()) {
            String name = e.getKey();
            Map<String, Object> want = e.getValue();
            boolean refused = want.containsKey("refused");
            for (String transport : new String[] {"ssh", "http"}) {
                total++;
                Path work = repos().freshCopy(name);
                try (Hg h = Hg.open(work.resolve(name))) {
                    TestHg.Out o;
                    if (transport.equals("ssh")) {
                        try (SshBridge ssh = new SshBridge(h, Map.of(), work, true, HgServerPolicy.defaults())) {
                            o = TestHg.run(work, "--config", "ui.ssh=" + ssh.uiSsh(), "clone", "--stream", "-U", "ssh://x@localhost/repo", "dst");
                        }
                    } else {
                        try (MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(h, HgServerPolicy.defaults()).build()
                                .service(req, res))) {
                            o = TestHg.run(work, "clone", "--stream", "-U", "http://127.0.0.1:" + c.port() + "/", "dst");
                        }
                    }
                    assertThat(o.rc()).as(o.out()).isZero();
                    Path dst = work.resolve("dst");
                    if (refused) {
                        // It falls back to an ordinary pull, and secret changesets do not come.
                        assertThat(o.out()).doesNotContain("stream-cloned");
                        assertThat(phasesOf(dst)).doesNotContain("secret").doesNotContain(" ");
                        assertThat(Files.exists(dst.resolve(".hg/store/data/b.i"))).isFalse();
                    } else {
                        assertThat(o.out()).contains("stream");
                        assertThat(phasesOf(dst)).isEqualTo(joined(want.get("received_phases")));
                        assertThat(rootsOf(dst)).isEqualTo(want.get("received_phaseroots"));
                    }
                } catch (AssertionError x) {
                    failures.add(name + " " + transport + ": " + x.getMessage());
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        System.out.println("S04 phaseroots wire: " + (total - failures.size()) + " / " + total);
        assertThat(failures).isEmpty();
    }

    /**
     * Stream receiving by this library (pull, E-55c): in scenes where the server sends a stream, the receiver ends up
     * with the same phases and {@code phaseroots} as hg, regardless of its own {@code phases.publish} value.
     */
    @Test
    void ourStreamPullKeepsTheReceivedPhaseRoots() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        List<String> failures = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : cases().entrySet()) {
            String name = e.getKey();
            Map<String, Object> want = e.getValue();
            if (want.containsKey("refused") || joined(want.get("received_phases")).contains("secret")) {
                continue; // receiving secret changesets is decided separately by the ordinary pull rules (S08 R-81)
            }
            for (String publish : new String[] {"true", "false"}) {
                Path work = repos().freshCopy(name);
                try (Hg server = Hg.open(work.resolve(name));
                        MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(server, HgServerPolicy.defaults()).build()
                                .service(req, res))) {
                    TestHg.run(work, "init", "dst", "--config", "format.use-persistent-nodemap=false");
                    Path dst = work.resolve("dst");
                    Files.writeString(dst.resolve(".hg/hgrc"), "[phases]\npublish=" + publish + "\n");
                    HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                            .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
                    try (Hg client = Hg.open(dst, OpenOptions.defaults().environment(env))) {
                        client.pull().setSource("http://127.0.0.1:" + c.port() + "/").setStream(true).call();
                    }
                    assertThat(phasesOf(dst)).isEqualTo(joined(want.get("received_phases")));
                    assertThat(rootsOf(dst)).isEqualTo(want.get("received_phaseroots"));
                } catch (AssertionError x) {
                    failures.add(name + " publish=" + publish + ": " + x.getMessage());
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        assertThat(failures).isEmpty();
    }

    /**
     * Applies the same judgment as S05 W-34b to the file as well: if a hidden phase (internal 96, archived 32) exists,
     * the stream is not produced even when secret changesets are allowed.
     */
    @Test
    void hiddenPhasesNeverGoIntoAStreamBundleFile() throws Exception {
        for (String number : new String[] {"32", "96"}) {
            Path work = repos().freshCopy("secret-allowed-publish-false");
            try {
                Path repo = work.resolve("secret-allowed-publish-false");
                Path roots = repo.resolve(".hg/store/phaseroots");
                String text = Files.readString(roots, StandardCharsets.ISO_8859_1);
                Files.writeString(roots, text.replaceAll("(?m)^2 ", number + " "), StandardCharsets.ISO_8859_1);
                Path out = work.resolve("s.hg");
                assertThatThrownBy(() -> bundle(repo, out)).as(number).isInstanceOf(HgRejectedException.class)
                        .extracting(x -> ((HgRejectedException) x).kind()).isEqualTo(HgErrorKind.SECRET);
                assertThat(Files.exists(out)).isFalse();
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
