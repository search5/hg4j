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
 * S08 클라이언트 쪽 공백 메우기(T-2, 재감사 2차 ②): R-14(서버가 {@code httppostargs} 를 광고하면 인자를 POST 몸통으로), R-14b 폐지(인자 합이 16 KiB 를 넘어도 서버 광고를 따름), R-40e(discovery 왕복
 * 2000 회 한도). 가짜 원격은 JDK 서버이고 옛 발견(branches)만 광고한다.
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
                // 클라이언트가 끊음
            } finally {
                h.close();
            }
        });
        s.start();
        servers.add(s);
        return s;
    }

    /** 요청의 인자: X-HgArg-n 을 이어 붙이거나 X-HgArgs-Post 길이만큼의 본문(형식은 {@code k=v&k=v}, 퍼센트 부호). */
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

    /** branches 의 답: 요청한 node 마다 한 줄(node 조상 p1 p2). */
    private static String branchLines(String nodes, boolean endless, String ancestor) {
        List<String> lines = new ArrayList<>();
        for (String n : nodes.trim().split(" ")) {
            lines.add(n + " " + (endless ? randomNode() : ancestor) + " " + (endless ? randomNode() : NULL) + " " + NULL);
        }
        return String.join("\n", lines) + "\n";
    }

    // ---- S08 R-14(2026-12-08): httppostargs 를 광고하면 인자는 POST 몸통으로 보낸다
    @Test
    void r14ArgumentsGoInThePostBodyWhenTheServerAdvertisesIt() throws Exception {
        List<String> manyHeads = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            manyHeads.add(randomNode());
        }
        String headsLine = String.join(" ", manyHeads) + "\n";
        // 지역 저장소의 첫 개정 node(changelog 색인 첫 항목의 32~52 바이트): 이것이 공통 조상이다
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
                // 가짜 서버는 changegroup 몸통을 주지 않으므로 어딘가에서 실패한다
                all.add("EXC " + expected);
            }
        }
        assertThat(viaPost).contains("branches");
        assertThat(viaHeaders).isEmpty();
    }

    // ---- S08 R-14b 폐지(2026-12-08 FIX-P): 인자 합이 16 KiB 를 넘어도 서버 광고를 따른다. httppostargs 가 없고 httpheader 만 광고하면 머리로 나눈다
    @Test
    void r14bAbolishedLargeArgumentsStillFollowTheServerAdvertisement() throws Exception {
        List<String> manyHeads = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            manyHeads.add(randomNode());
        }
        String headsLine = String.join(" ", manyHeads) + "\n";
        // 지역 저장소의 첫 개정 node(changelog 색인 첫 항목의 32~52 바이트): 이것이 공통 조상이다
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
                // 가짜 서버는 changegroup 몸통을 주지 않으므로 어딘가에서 실패한다
                all.add("EXC " + expected);
            }
        }
        assertThat(viaHeaders).as("20 KiB 가 넘는 인자도 광고한 대로 머리로 나눈다").contains("branches");
        assertThat(viaPost).as("폐지된 16 KiB 규칙으로 POST 로 바꾸지 않는다").isEmpty();
    }

    // ---- S08 R-14: 인자는 X-HgArg-<n> 머리로 광고한 길이 이하로 나뉘고 POST 로 바꾸지 않는다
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
                // 가짜 서버는 bundle 몸통을 주지 않는다
            }
        }
        assertThat(widths).as("heads 인자(약 4 KiB)가 머리 여럿으로").isNotEmpty();
        assertThat(widths.get(0)).isGreaterThan(1);
        assertThat(widths.get(1)).isLessThanOrEqualTo(512);
        assertThat(posted).containsOnly(false);
    }

    // ---- S08 R-40e: discovery 왕복은 2000 회까지이고 넘으면 pull 이 실패한다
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

    // ---- S08 R-85b: cbattempted(서버가 clonebundles 를 광고할 때만 보낸다: 광고 없는 서버에는 인자가 없다) 는 clone bundle 을 쓸 수 있는 상태면 1, 아니면 0(구현의 값 규칙)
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
                    // 가짜 서버는 bundle 을 주지 않는다
                }
            }
            assertThat(seen).as("useCloneBundles=" + useBundles + " " + cmds).containsExactly(useBundles ? "1" : "0");
        }
    }
}
