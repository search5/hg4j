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
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SEC (S08 R-7, R-23): when pulling from a URL that embeds a password (success, alias, refused connection, wrong
 * {@code lfs.url}), the password does not survive anywhere: not in repository files, the hook environment, the result
 * or any exception message.
 */
class SecPasswordPullTest {
    private static final String SECRET = "s3cretPW";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .addressPolicy(AddressPolicy.builder().allow("127.0.0.0/8").build()).build());
    }

    private static List<Path> carrying(Path root, Path except) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                if (!p.equals(except) && new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1).contains(SECRET)) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    private static String trace(Throwable t) {
        StringWriter w = new StringWriter();
        t.printStackTrace(new PrintWriter(w));
        return w.toString();
    }

    @Test
    void 비밀번호_든_주소와_별칭의_pull_은_저장소_파일과_훅_환경에_비밀번호를_남기지_않는다() throws Exception {
        ContainerFx.Maker maker = (app, base, hl) -> ContainerHost.tomcat(app, base, hl);
        Path work = SafeFiles.newTempDir("secpw-");
        try (ContainerFx fx = ContainerFx.linear(maker, null, 0)) {
            Path dst = work.resolve("dst");
            Hg.init().setDirectory(dst).setOptions(options()).call().close();
            String url = "http://alice:" + SECRET + "@127.0.0.1:" + fx.port() + "/";
            Path env = work.resolve("env");
            Path rc = dst.resolve(".hg/hgrc");
            Files.writeString(rc, "[paths]\ndefault = " + url + "\n[hooks]\n"
                    + "pretxnchangegroup.a = env >> '" + env + "'\nchangegroup.a = env >> '" + env + "'\n"
                    + "incoming.a = env >> '" + env + "'\ntxnclose.a = env >> '" + env + "'\n");
            String result;
            try (Hg hg = Hg.open(dst, options())) {
                result = String.valueOf(hg.pull().setSource(url).call());
            }
            assertThat(result).doesNotContain(SECRET);
            assertThat(Files.readString(env)).contains("HG_URL=http://alice:***@127.0.0.1").doesNotContain(SECRET);
            assertThat(carrying(dst, rc)).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S09 L-50, R-90a: for each shape of {@code lfs.url} value (with a password, empty, unknown scheme, blank), the password appears in no result, error text or file. */
    @Test
    void 비밀번호_든_lfs_url_과_그밖의_모양은_결과와_오류_글에_비밀번호를_싣지_않는다() throws Exception {
        ContainerFx.Maker maker = (app, base, hl) -> ContainerHost.tomcat(app, base, hl);
        Path work = SafeFiles.newTempDir("secpwlfs-");
        try (ContainerFx fx = ContainerFx.lfs(maker)) {
            List<String> values = List.of(
                    "http://alice:" + SECRET + "@127.0.0.1:" + fx.port() + "/.git/info/lfs",
                    "http://alice:" + SECRET + " x@127.0.0.1:" + fx.port() + "/.git/info/lfs",
                    "http://alice:" + SECRET + "@127.0.0.1:1/.git/info/lfs",
                    "ftp://alice:" + SECRET + "@127.0.0.1/x",
                    "alice:" + SECRET + "@127.0.0.1/x",
                    "file://alice:" + SECRET + "@host/x",
                    "file:" + SECRET,
                    "");
            int i = 0;
            for (String value : values) {
                Path dst = work.resolve("dst" + i++);
                Hg.init().setDirectory(dst).setOptions(options()).call().close();
                Path rc = dst.resolve(".hg/hgrc");
                Files.writeString(rc, "[extensions]\nlfs =\n[lfs]\nusercache = " + work.resolve("uc" + i) + "\nurl = " + value + "\n");
                String shown = value.replace(SECRET, "***");
                try (Hg hg = Hg.open(dst, options())) {
                    String result = String.valueOf(hg.pull().setSource(fx.url()).call());
                    assertThat(result).as(shown).doesNotContain(SECRET);
                } catch (Exception e) {
                    // When the value after "file:" is itself the secret, the failure comes from a nonexistent path, so the cause chain is inspected as well
                    assertThat(trace(e)).as(shown).doesNotContain(SECRET);
                }
                assertThat(carrying(dst, rc)).as(shown).isEmpty();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S08 R-24, R-90a: when the configured {@code lfs.url} has a different origin from the source, the source's credentials are sent with neither the batch request nor the object requests. */
    @Test
    void 다른_origin_의_lfs_url_과_href_에는_원본의_자격이_가지_않는다() throws Exception {
        ContainerFx.Maker maker = (app, base, hl) -> ContainerHost.tomcat(app, base, hl);
        Path work = SafeFiles.newTempDir("secpwother-");
        List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer other = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String otherUrl = "http://127.0.0.1:" + other.getAddress().getPort();
        other.createContext("/", h -> {
            seen.add(h.getRequestMethod() + " " + h.getRequestHeaders().getFirst("Authorization"));
            String body = new String(h.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"oid\":\"([0-9a-f]{64})\",\"size\":(\\d+)").matcher(body);
            StringBuilder out = new StringBuilder("{\"objects\":[");
            String sep = "";
            while (m.find()) {
                out.append(sep).append("{\"oid\":\"").append(m.group(1)).append("\",\"size\":").append(m.group(2))
                        .append(",\"actions\":{\"download\":{\"href\":\"").append(otherUrl).append("/o\"}}}");
                sep = ",";
            }
            byte[] b = out.append("]}").toString().getBytes(StandardCharsets.UTF_8);
            h.sendResponseHeaders(200, b.length);
            h.getResponseBody().write(b);
            h.close();
        });
        other.start();
        try (ContainerFx fx = ContainerFx.lfs(maker)) {
            Path dst = work.resolve("dst");
            Hg.init().setDirectory(dst).setOptions(options()).call().close();
            Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\nusercache = " + work.resolve("uc") + "\nurl = "
                    + otherUrl + "/lfs\n");
            try (Hg hg = Hg.open(dst, options())) {
                hg.pull().setSource("http://alice:" + SECRET + "@127.0.0.1:" + fx.port() + "/").call();
            }
            assertThat(seen).anyMatch(l -> l.startsWith("POST ")).anyMatch(l -> l.startsWith("GET "))
                    .allMatch(l -> l.endsWith(" null"));
        } finally {
            other.stop(0);
            SafeFiles.deleteTree(work);
        }
    }

    /** S10 B-50: the alias of a password-bearing URL becomes the suffix of a diverged bookmark name ({@code <name>@<alias>}) and the password is left nowhere. */
    @Test
    void 비밀번호_든_별칭은_갈라진_bookmark_의_이름이_되고_비밀번호를_남기지_않는다() throws Exception {
        ContainerFx.Maker maker = (app, base, hl) -> ContainerHost.tomcat(app, base, hl);
        Path work = SafeFiles.newTempDir("secpwbm-");
        try (ContainerFx fx = ContainerFx.linear(maker, null, 0)) {
            hg(fx.repo, "bookmark", "-r", "4", "bm");
            Path dst = work.resolve("dst");
            hg(work, "init", dst.toString());
            String url = "http://alice:" + SECRET + "@127.0.0.1:" + fx.port() + "/";
            Path rc = dst.resolve(".hg/hgrc");
            Files.writeString(rc, "[paths]\nsecretsrc = " + url + "\n");
            try (Hg hg = Hg.open(dst, options())) {
                hg.pull().setSource(url).call();
            }
            hg(dst, "update", "-q", "-C", "-r", "2");
            Files.writeString(dst.resolve("local"), "l\n");
            hg(dst, "commit", "-q", "-A", "-m", "local", "-u", "t", "-d", "0 0", "local");
            hg(dst, "bookmark", "-f", "-r", ".", "bm");
            try (Hg hg = Hg.open(dst, options())) {
                assertThat(String.valueOf(hg.pull().setSource(url).call())).doesNotContain(SECRET);
            }
            assertThat(hg(dst, "bookmarks")).contains("bm@secretsrc").doesNotContain(SECRET);
            assertThat(carrying(dst, rc)).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static String hg(Path dir, String... args) throws Exception {
        io.github.search5.hg4j.internal.TestHg.Out o = io.github.search5.hg4j.internal.TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    @Test
    void 실패한_pull_의_예외_글과_원인에_비밀번호가_없다() throws Exception {
        Path work = SafeFiles.newTempDir("secpwfail-");
        try {
            int closed;
            try (ServerSocket s = new ServerSocket(0)) {
                closed = s.getLocalPort();
            }
            Path dst = work.resolve("dst");
            Hg.init().setDirectory(dst).setOptions(options()).call().close();
            List<String> urls = List.of(
                    "http://alice:" + SECRET + "@127.0.0.1:" + closed + "/",
                    "http://alice:" + SECRET + "@127.0.0.1:99999/",
                    "http://alice:" + SECRET + "@127.0.0.1:" + closed + "/?q=1",
                    "http://alice:" + SECRET + " x@127.0.0.1:" + closed + "/",
                    "http://alice:" + SECRET + "%zz@127.0.0.1:" + closed + "/",
                    "http://alice:" + SECRET + "@[::1/",
                    "https://alice:" + SECRET + "@10.0.0.1/",
                    "ftp://alice:" + SECRET + "@127.0.0.1/",
                    "ssh://alice:" + SECRET + "@127.0.0.1/r",
                    "alice:" + SECRET + "@127.0.0.1:/r");
            try (Hg hg = Hg.open(dst, options())) {
                for (String url : urls) {
                    try {
                        hg.pull().setSource(url).call();
                    } catch (Exception e) {
                        assertThat(trace(e)).as(url.replace(SECRET, "***")).doesNotContain(SECRET);
                    }
                }
            }
            assertThat(carrying(dst, dst.resolve(".hg/hgrc"))).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
