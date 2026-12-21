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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S08 client-side gap-filling (T-2): R-14 (when the server advertises {@code httppostargs}, arguments go in the POST body), R-14b retired (the server's advertisement is followed even when the combined arguments exceed 16 KiB), R-40e (discovery round trips are
 * capped at 2000). The fake remote is a JDK server that advertises only the legacy discovery (branches).
 */
class S08RemoteGapTest {
    private static RepoBundle repos;
    private Path work;
    private final List<HttpServer> servers = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        synchronized (S08RemoteGapTest.class) {
            if (repos == null) {
                repos = Vectors.bundle("S08", "repos.tar.xz");
            }
        }
        work = SafeFiles.newTempDir("s08gap-");
        S08VectorTest.copyTree(repos.master().resolve("src"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws IOException {
        servers.forEach(s -> s.stop(0));
        SafeFiles.deleteTree(work);
    }

    private interface Handler {
        void handle(HttpExchange h, String cmd, Map<String, String> args) throws IOException;
    }

    private HttpServer serve(Handler handler) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        s.createContext("/", h -> {
            String q = h.getRequestURI().getRawQuery();
            String cmd = q == null ? "" : q.replaceFirst("^cmd=", "").replaceFirst("&.*", "");
            try {
                handler.handle(h, cmd, argsOf(h));
            } catch (IOException e) {
                // the client hung up
            } finally {
                h.close();
            }
        });
        s.start();
        servers.add(s);
        return s;
    }

    /** The arguments of a request: the concatenated X-HgArg-n headers, or a body of X-HgArgs-Post bytes (format {@code k=v&k=v}, percent-encoded). */
    private static Map<String, String> argsOf(HttpExchange h) throws IOException {
        StringBuilder text = new StringBuilder();
        String post = h.getRequestHeaders().getFirst("X-HgArgs-Post");
        if (post != null) {
            text.append(new String(h.getRequestBody().readNBytes(Integer.parseInt(post)), StandardCharsets.ISO_8859_1));
        } else {
            for (int i = 1; h.getRequestHeaders().getFirst("X-HgArg-" + i) != null; i++) {
                text.append(h.getRequestHeaders().getFirst("X-HgArg-" + i));
            }
        }
        Map<String, String> m = new java.util.LinkedHashMap<>();
        for (String kv : text.toString().split("&")) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
                m.put(kv.substring(0, eq), java.net.URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.ISO_8859_1));
            }
        }
        return m;
    }

    private static void text(HttpExchange h, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.ISO_8859_1);
        h.getResponseHeaders().add("Content-Type", "application/mercurial-0.1");
        h.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
        if (b.length > 0) {
            h.getResponseBody().write(b);
        }
    }

    private static String url(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort() + "/";
    }

    private Hg open() throws Exception {
        return Hg.open(work.resolve("dst"), OpenOptions.defaults().environment(
                HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build()));
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private static String randomNode() {
        byte[] b = new byte[20];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private static final String NULL = "0".repeat(40);

    /** The answer to branches: one line per requested node (node ancestor p1 p2). */
    private static String branchLines(String nodes, boolean endless, String ancestor) {
        List<String> lines = new ArrayList<>();
        for (String n : nodes.trim().split(" ")) {
            lines.add(n + " " + (endless ? randomNode() : ancestor) + " " + (endless ? randomNode() : NULL) + " " + NULL);
        }
        return String.join("\n", lines) + "\n";
    }

    // ---- S08 R-14: when httppostargs is advertised, the arguments are sent in the POST body
    @Test
    void r14ArgumentsGoInThePostBodyWhenTheServerAdvertisesIt() throws Exception {
        List<String> manyHeads = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            manyHeads.add(randomNode());
        }
        String headsLine = String.join(" ", manyHeads) + "\n";
        // node of the first revision of the local repository (bytes 32 to 52 of the first changelog index entry): it is the common ancestor
        byte[] idx = java.nio.file.Files.readAllBytes(work.resolve("dst/.hg/store/00changelog.i"));
        String localRoot = HexFormat.of().formatHex(idx, 32, 52);
        List<String> viaPost = new CopyOnWriteArrayList<>();
        List<String> viaHeaders = new CopyOnWriteArrayList<>();
        List<String> all = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd, args) -> {
            all.add(cmd + " " + h.getRequestMethod() + " args=" + args.keySet() + " " + h.getRequestHeaders().keySet());
            if (cmd.equals("capabilities")) {
                text(h, "branchmap lookup httppostargs");
                return;
            }
            if (h.getRequestHeaders().getFirst("X-HgArgs-Post") != null) {
                viaPost.add(cmd);
            } else if (h.getRequestHeaders().getFirst("X-HgArg-1") != null) {
                viaHeaders.add(cmd);
            }
            switch (cmd) {
                case "heads" -> text(h, headsLine);
                case "branches" -> text(h, branchLines(args.getOrDefault("nodes", ""), false, localRoot));
                case "between" -> text(h, "\n".repeat(args.getOrDefault("pairs", "").split(" ").length));
                default -> text(h, "");
            }
        });
        try (Hg h = open()) {
            try {
                h.pull().setSource(url(s)).setUseCloneBundles(false).call();
            } catch (Exception expected) {
                // the fake server gives no changegroup body, so the pull fails somewhere
                all.add("EXC " + expected);
            }
        }
        assertThat(viaPost).contains("branches");
        assertThat(viaHeaders).isEmpty();
    }

    // ---- S08 R-14b retired: the server's advertisement is followed even when the combined arguments exceed 16 KiB. Without httppostargs and with only httpheader advertised, the arguments are split across headers
    @Test
    void r14bAbolishedLargeArgumentsStillFollowTheServerAdvertisement() throws Exception {
        List<String> manyHeads = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            manyHeads.add(randomNode());
        }
        String headsLine = String.join(" ", manyHeads) + "\n";
        // node of the first revision of the local repository (bytes 32 to 52 of the first changelog index entry): it is the common ancestor
        byte[] idx = java.nio.file.Files.readAllBytes(work.resolve("dst/.hg/store/00changelog.i"));
        String localRoot = HexFormat.of().formatHex(idx, 32, 52);
        List<String> viaPost = new CopyOnWriteArrayList<>();
        List<String> viaHeaders = new CopyOnWriteArrayList<>();
        List<String> all = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd, args) -> {
            all.add(cmd + " " + h.getRequestMethod() + " args=" + args.keySet() + " " + h.getRequestHeaders().keySet());
            if (cmd.equals("capabilities")) {
                text(h, "branchmap lookup httpheader=512");
                return;
            }
            if (h.getRequestHeaders().getFirst("X-HgArgs-Post") != null) {
                viaPost.add(cmd);
            } else if (h.getRequestHeaders().getFirst("X-HgArg-1") != null) {
                viaHeaders.add(cmd);
            }
            switch (cmd) {
                case "heads" -> text(h, headsLine);
                case "branches" -> text(h, branchLines(args.getOrDefault("nodes", ""), false, localRoot));
                case "between" -> text(h, "\n".repeat(args.getOrDefault("pairs", "").split(" ").length));
                default -> text(h, "");
            }
        });
        try (Hg h = open()) {
            try {
                h.pull().setSource(url(s)).setUseCloneBundles(false).call();
            } catch (Exception expected) {
                // the fake server gives no changegroup body, so the pull fails somewhere
                all.add("EXC " + expected);
            }
        }
        assertThat(viaHeaders).as("20 KiB 가 넘는 인자도 광고한 대로 머리로 나눈다").contains("branches");
        assertThat(viaPost).as("폐지된 16 KiB 규칙으로 POST 로 바꾸지 않는다").isEmpty();
    }

    // ---- S08 R-14: the arguments are split across X-HgArg-<n> headers at no more than the advertised length, and the request is not switched to POST
    @Test
    void r14MediumArgumentsAreSplitAcrossHeadersNoWiderThanTheAdvertisedWidth() throws Exception {
        List<String> heads = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            heads.add(randomNode());
        }
        String headsLine = String.join(" ", heads) + "\n";
        byte[] idx = java.nio.file.Files.readAllBytes(work.resolve("dst/.hg/store/00changelog.i"));
        String localRoot = HexFormat.of().formatHex(idx, 32, 52);
        List<Integer> widths = new CopyOnWriteArrayList<>();
        List<Boolean> posted = new CopyOnWriteArrayList<>();
        HttpServer s = serve((h, cmd, args) -> {
            if (cmd.equals("capabilities")) {
                text(h, "branchmap lookup httpheader=512");
                return;
            }
            if (!cmd.equals("heads") && !cmd.equals("branches") && !cmd.equals("between")) {
                int n = 1;
                int max = 0;
                while (h.getRequestHeaders().getFirst("X-HgArg-" + n) != null) {
                    max = Math.max(max, h.getRequestHeaders().getFirst("X-HgArg-" + n).length());
                    n++;
                }
                widths.add(n - 1);
                widths.add(max);
                posted.add(h.getRequestHeaders().getFirst("X-HgArgs-Post") != null);
            }
            switch (cmd) {
                case "heads" -> text(h, headsLine);
                case "branches" -> text(h, branchLines(args.getOrDefault("nodes", ""), false, localRoot));
                case "between" -> text(h, "\n".repeat(args.getOrDefault("pairs", "").split(" ").length));
                default -> text(h, "");
            }
        });
        try (Hg h = open()) {
            try {
                h.pull().setSource(url(s)).setUseCloneBundles(false).call();
            } catch (Exception expected) {
                // the fake server gives no bundle body
            }
        }
        assertThat(widths).as("heads 인자(약 4 KiB)가 머리 여럿으로").isNotEmpty();
        assertThat(widths.get(0)).isGreaterThan(1);
        assertThat(widths.get(1)).isLessThanOrEqualTo(512);
        assertThat(posted).containsOnly(false);
    }

    // ---- S08 R-40e: discovery round trips are allowed up to 2000, and beyond that the pull fails
    @Test
    void r40eEndlessDiscoveryStopsAfter2000RoundTripsAndPullFails() throws Exception {
        AtomicInteger branchCalls = new AtomicInteger();
        HttpServer s = serve((h, cmd, args) -> {
            switch (cmd) {
                case "capabilities" -> text(h, "branchmap lookup");
                case "heads" -> text(h, randomNode() + "\n");
                case "branches" -> {
                    branchCalls.incrementAndGet();
                    text(h, branchLines(args.getOrDefault("nodes", ""), true, NULL));
                }
                default -> text(h, "");
            }
        });
        try (Hg h = open()) {
            assertThatThrownBy(() -> h.pull().setSource(url(s)).setUseCloneBundles(false).call())
                    .isInstanceOf(io.github.search5.hg4j.errors.HgException.class);
        }
        assertThat(branchCalls.get()).as("한도 2000 회에서 멈춘다").isBetween(2000, 2002);
    }

    // ---- S08 R-85b: cbattempted (sent only when the server advertises clonebundles; a server that does not advertise it gets no such argument) is 1 when a clone bundle can be used and 0 otherwise (the implementation's value rule)
    @Test
    void r85bCbattemptedIsOneWhenCloneBundlesCanBeUsedAndZeroWhenSwitchedOff() throws Exception {
        for (boolean useBundles : new boolean[] {true, false}) {
            S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("e" + useBundles));
            List<String> seen = new CopyOnWriteArrayList<>();
            List<String> cmds = new CopyOnWriteArrayList<>();
            HttpServer s = serve((h, cmd, args) -> {
                cmds.add(cmd + args.keySet());
                switch (cmd) {
                    case "capabilities" -> text(h, "batch getbundle known lookup bundle2=HG20%0Achangegroup%3D02 branchmap clonebundles");
                    case "heads" -> text(h, "bad81ee0f28c44af83e0a2de782d0e667afbcfd7\n");
                    case "batch" -> text(h, "bad81ee0f28c44af83e0a2de782d0e667afbcfd7\n;");
                    case "getbundle" -> {
                        seen.add(args.getOrDefault("cbattempted", "<없음>"));
                        text(h, "");
                    }
                    default -> text(h, "");
                }
            });
            try (Hg h = Hg.open(work.resolve("e" + useBundles), OpenOptions.defaults().environment(
                    HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build()))) {
                try {
                    h.pull().setSource(url(s)).setUseCloneBundles(useBundles).call();
                } catch (Exception expected) {
                    // the fake server gives no bundle
                }
            }
            assertThat(seen).as("useCloneBundles=" + useBundles + " " + cmds).containsExactly(useBundles ? "1" : "0");
        }
    }
}
