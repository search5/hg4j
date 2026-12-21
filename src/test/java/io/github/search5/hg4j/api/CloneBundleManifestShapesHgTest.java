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

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Read-rule candidate R3b2-19 (S08 section 9, R-85a): the shapes of the lines of the clone bundle listing (manifest) that a client reads. The {@code .hg/clonebundles.manifest} of a real hg server
 * is rewritten per case, and a static server (a JDK server started by the test) serves a bundle made with {@code hg bundle}.
 * A real hg 7.2 client ({@code hg clone}) and this library's pull are pointed at the same server, and the request paths the static server saw, the outcome, and the received revisions
 * are compared. Cases where this library is stricter or differs are listed in {@link #DIFFERENT}.
 */
class CloneBundleManifestShapesHgTest {
    private static Path work;
    private static Path src;
    private static byte[] bundle;
    private static HttpServer stat;
    private static final List<String> HITS = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void build() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("cbmanifest-");
        src = work.resolve("src");
        assertThat(TestHg.run(work, "init", src.toString()).rc()).isZero();
        for (int i = 1; i <= 3; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(src, "add", "f" + i).rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "c" + i).rc()).isZero();
        }
        Path b = work.resolve("b.hg");
        assertThat(TestHg.run(src, "bundle", "-a", "--type", "none-v2", b.toString()).rc()).isZero();
        bundle = Files.readAllBytes(b);
        stat = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stat.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        stat.createContext("/", h -> {
            HITS.add(h.getRequestURI().getPath());
            try {
                if (h.getRequestURI().getPath().startsWith("/b")) {
                    h.sendResponseHeaders(200, bundle.length);
                    h.getResponseBody().write(bundle);
                } else {
                    h.sendResponseHeaders(404, -1);
                }
            } finally {
                h.close();
            }
        });
        stat.start();
    }

    @AfterAll
    static void clean() throws Exception {
        if (stat != null) {
            stat.stop(0);
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Obs(boolean ok, String revs, String hits) {}

    private static String u() {
        return "http://127.0.0.1:" + stat.getAddress().getPort() + "/b.hg";
    }

    /** Listing texts per case: {@code {U}} is replaced by the bundle URL of the static server. */
    private static Map<String, String> cases() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("spec-ok", "{U} BUNDLESPEC=none-v2\n");
        m.put("no-attributes", "{U}\n");
        m.put("crlf", "{U} BUNDLESPEC=none-v2\r\n");
        m.put("no-final-newline", "{U} BUNDLESPEC=none-v2");
        m.put("tab-separated", "{U}\tBUNDLESPEC=none-v2\n");
        m.put("many-spaces", "{U}    BUNDLESPEC=none-v2   \n");
        m.put("leading-space", "  {U} BUNDLESPEC=none-v2\n");
        m.put("blank-lines-around", "\n\n{U} BUNDLESPEC=none-v2\n\n");
        m.put("relative-url", "b.hg BUNDLESPEC=none-v2\n");
        m.put("absolute-path-url", "/b.hg BUNDLESPEC=none-v2\n");
        m.put("upper-scheme", "{UU} BUNDLESPEC=none-v2\n");
        m.put("lower-key", "{U} bundlespec=none-v2\n");
        m.put("percent-key", "{U} BUNDLESP%45C=none-v2\n");
        m.put("percent-value", "{U} BUNDLESPEC=none%2Dv2\n");
        m.put("plus-in-value", "{U} BUNDLESPEC=none+v2\n");
        m.put("attribute-without-equals", "{U} BUNDLESPEC=none-v2 flag\n");
        m.put("only-equals-attribute", "{U} = BUNDLESPEC=none-v2\n");
        m.put("empty-value", "{U} BUNDLESPEC=\n");
        m.put("duplicate-key-last-wins", "{U} BUNDLESPEC=bogus-v9 BUNDLESPEC=none-v2\n");
        m.put("duplicate-key-bad-last", "{U} BUNDLESPEC=none-v2 BUNDLESPEC=bogus-v9\n");
        m.put("unknown-spec", "{U} BUNDLESPEC=bogus-v9\n");
        m.put("unsupported-scheme-then-ok", "ftp://127.0.0.1/b.hg BUNDLESPEC=none-v2\n{U} BUNDLESPEC=none-v2\n");
        m.put("file-scheme", "file:///etc/passwd BUNDLESPEC=none-v2\n");
        m.put("empty-manifest", "");
        m.put("only-blank-line", "\n");
        m.put("comment-like-line", "# {U}\n");
        m.put("requiressni-true", "{U} BUNDLESPEC=none-v2 REQUIRESNI=true\n");
        m.put("requiressni-false", "{U} BUNDLESPEC=none-v2 REQUIRESNI=false\n");
        m.put("requiredram-small", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1B\n");
        m.put("requiredram-huge", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=99999GB\n");
        m.put("requiredram-garbage", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=lots\n");
        m.put("url-with-query", "{U}?x=1 BUNDLESPEC=none-v2\n");
        m.put("url-with-fragment", "{U}#frag BUNDLESPEC=none-v2\n");
        m.put("url-percent-encoded", "http://127.0.0.1:{P}/%62.hg BUNDLESPEC=none-v2\n");
        m.put("digest-wrong", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + "0".repeat(64) + "\n");
        m.put("digest-unknown-name", "{U} BUNDLESPEC=none-v2 DIGEST=nosuchalgo:abc\n");
        m.put("digest-no-colon", "{U} BUNDLESPEC=none-v2 DIGEST=abc\n");
        String right = sha("SHA-256");
        m.put("digest-right", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + "\n");
        m.put("digest-upper-hex", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right.toUpperCase(java.util.Locale.ROOT) + "\n");
        m.put("digest-upper-name", "{U} BUNDLESPEC=none-v2 DIGEST=SHA256:" + right + "\n");
        m.put("digest-sha1-right", "{U} BUNDLESPEC=none-v2 DIGEST=sha1:" + sha("SHA-1") + "\n");
        m.put("digest-sha512-right", "{U} BUNDLESPEC=none-v2 DIGEST=sha512:" + sha("SHA-512") + "\n");
        m.put("digest-md5-right", "{U} BUNDLESPEC=none-v2 DIGEST=md5:" + sha("MD5") + "\n");
        m.put("digest-list-right-first", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + ",sha1:" + "0".repeat(40) + "\n");
        m.put("digest-list-wrong-first", "{U} BUNDLESPEC=none-v2 DIGEST=sha1:" + "0".repeat(40) + ",sha256:" + right + "\n");
        m.put("digest-empty-hex", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:\n");
        m.put("digest-empty-value", "{U} BUNDLESPEC=none-v2 DIGEST=\n");
        m.put("digest-short-hex", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:abc\n");
        m.put("digest-non-hex", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + "z".repeat(64) + "\n");
        m.put("digest-long-hex", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + "00\n");
        m.put("digest-256right-512wrong", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + ",sha512:" + "0".repeat(128) + "\n");
        m.put("digest-512right-256wrong", "{U} BUNDLESPEC=none-v2 DIGEST=sha512:" + sha("SHA-512") + ",sha256:" + "0".repeat(64) + "\n");
        m.put("digest-sha1-only-wrong", "{U} BUNDLESPEC=none-v2 DIGEST=sha1:" + "0".repeat(40) + "\n");
        m.put("digest-two-colons", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + ":x\n");
        m.put("digest-trailing-comma", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + ",\n");
        m.put("digest-space-in-list", "{U} BUNDLESPEC=none-v2 DIGEST=sha256:" + right + "%2Csha1:" + "0".repeat(40) + "\n");
        m.put("requiredram-1tb", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1TB\n");
        m.put("requiredram-1kb", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1KB\n");
        m.put("requiredram-1mb", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1MB\n");
        m.put("requiredram-fraction", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1.5GB\n");
        m.put("requiredram-lower-unit", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1gb\n");
        m.put("requiredram-no-unit", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=1024\n");
        m.put("requiredram-zero", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=0\n");
        m.put("requiredram-negative", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=-1\n");
        m.put("requiredram-huge-tb", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=99999TB\n");
        m.put("requiredram-empty", "{U} BUNDLESPEC=none-v2 REQUIREDRAM=\n");
        m.put("requiresni-garbage", "{U} BUNDLESPEC=none-v2 REQUIRESNI=maybe\n");
        m.put("requiresni-upper", "{U} BUNDLESPEC=none-v2 REQUIRESNI=TRUE\n");
        m.put("second-line-fallback-order", "http://127.0.0.1:{P}/missing.hg BUNDLESPEC=none-v2\n{U} BUNDLESPEC=none-v2\n");
        // the stream= value of BUNDLESPEC (S04 E-82)
        m.put("stream-empty", "{U} BUNDLESPEC=none-v2;stream=\n");
        m.put("stream-v1", "{U} BUNDLESPEC=none-v2;stream=v1\n");
        m.put("stream-v3", "{U} BUNDLESPEC=none-v2;stream=v3\n");
        m.put("stream-no-value", "{U} BUNDLESPEC=none-v2;stream\n");
        m.put("spec-empty-item", "{U} BUNDLESPEC=none-v2;;x=1\n");
        m.put("spec-trailing-semicolon", "{U} BUNDLESPEC=none-v2;\n");
        m.put("spec-other-no-value", "{U} BUNDLESPEC=none-v2;foo\n");
        m.put("stream-empty-then-ok", "{U}?a BUNDLESPEC=none-v2;stream=v9\n{U} BUNDLESPEC=none-v2\n");
        return m;
    }

    /** Where this library deliberately differs from hg and why (stricter than the original, or a difference set by the specification). */
    private static final Map<String, String> DIFFERENT = Map.of(
            "stream-v1", "stream 이라 적은 줄은 응용이 stream 을 켜지 않으면 받지 않는다(R-88: 검증할 수 없는 자료); hg 는 값을 보지 않고 받음",
            "stream-v3", "위와 같음",
            "requiredram-negative", "부호는 값 문법에 없다(S08 R-85d, 2026-12-08): hg 는 파이썬 int 로 읽어 씀",
            "attribute-without-equals", "실제 hg 는 = 없는 칸을 만나면 파이썬 예외(ValueError)로 clone 이 죽음(관찰): 서버가 준 목록 때문에 클라이언트가 죽으면 안 되므로 S04 E-48 대로 그 칸만 속성으로 보지 않고 받음",
            "comment-like-line", "위와 같음(# 로 시작하는 줄의 둘째 칸이 = 없는 칸): hg 는 예외로 죽고 우리는 그 칸을 버림");

    private static String sha(String algo) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance(algo).digest(bundle));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String manifest(String raw) {
        return raw.replace("{UU}", u().replaceFirst("^http", "HTTP")).replace("{U}", u()).replace("{P}", Integer.toString(stat.getAddress().getPort()));
    }

    private static Obs observe(Path dst, boolean ok) throws Exception {
        String revs = TestHg.run(dst, "log", "-T", "{rev} ").out().trim();
        return new Obs(ok, revs, String.join(",", new TreeSet<>(HITS)));
    }

    @Test
    void manifestLineShapesAreReadLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, String> c : cases().entrySet()) {
            Files.writeString(src.resolve(".hg/clonebundles.manifest"), manifest(c.getValue()), StandardCharsets.ISO_8859_1);
            try (RemoteFixtures.HgServe serve = new RemoteFixtures.HgServe(work, src, List.of("extensions.clonebundles="))) {
                String url = "http://127.0.0.1:" + serve.port + "/";
                HITS.clear();
                Path hd = work.resolve("h-" + c.getKey());
                int rc = TestHg.run(work, "clone", "-q", "--noupdate", url, hd.toString()).rc();
                Obs h = rc == 0 ? observe(hd, true) : new Obs(false, "", String.join(",", new TreeSet<>(HITS)));
                HITS.clear();
                Path od = work.resolve("o-" + c.getKey());
                assertThat(TestHg.run(work, "init", od.toString()).rc()).isZero();
                HgEnvironment env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build();
                boolean ok = true;
                try (Hg g = Hg.open(od, OpenOptions.defaults().environment(env))) {
                    g.pull().setSource(url).call();
                } catch (Throwable t) {
                    ok = false;
                    System.err.println(c.getKey() + " ours-error " + t);
                }
                Obs o = observe(od, ok);
                System.err.println(c.getKey() + " hg=" + h + " ours=" + o);
                if (!h.equals(o) && !DIFFERENT.containsKey(c.getKey())) {
                    diffs.append(c.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
        }
        assertThat(diffs.toString()).isEmpty();
    }
}
