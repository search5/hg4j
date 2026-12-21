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

import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * SEC (S05 W-3, S06 T-7, S07 R-73, S16 R-2): with a broken repository or configuration, the answers to anonymous and
 * authenticated requests (status, headers, body, and both SSH flows) never expose a server file path, an exception
 * class name or a stack trace.
 */
class SecErrorLeakTest {
    private static final List<String> FORBIDDEN = List.of("Exception", "\tat ", "io.github.search5", "java.nio", "java.io.", ".java:");

    private interface Damage {
        void apply(Path repo) throws IOException;
    }

    private static void write(Path p, String s) throws IOException {
        Files.writeString(p, s, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void mode(Path p, String m) throws IOException {
        if (Files.exists(p)) {
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(m));
        }
    }

    private static void garbage(Path p) throws IOException {
        byte[] b = new byte[200];
        java.util.Arrays.fill(b, (byte) 0x5a);
        Files.write(p, b);
    }

    private static void truncate(Path p, int drop) throws IOException {
        byte[] b = Files.readAllBytes(p);
        Files.write(p, java.util.Arrays.copyOf(b, Math.max(0, b.length - drop)));
    }

    private static Map<String, Damage> damages() {
        Map<String, Damage> m = new java.util.LinkedHashMap<>();
        m.put("none", r -> { });
        m.put("hgrc-syntax", r -> write(r.resolve(".hg/hgrc"), "\n[a[b]\n"));
        m.put("hgrc-include-dir", r -> write(r.resolve(".hg/hgrc"), "\n%include " + r.resolve(".hg/store") + "\n"));
        m.put("hgrc-bad-int", r -> write(r.resolve(".hg/hgrc"), "\n[server]\nmaxhttpheaderlen = x\nzliblevel = y\n[ui]\ntimeout = z\n"));
        m.put("hgrc-unreadable", r -> mode(r.resolve(".hg/hgrc"), "---------"));
        m.put("requires-unknown", r -> write(r.resolve(".hg/requires"), "zzz-unknown\n"));
        m.put("requires-unreadable", r -> mode(r.resolve(".hg/requires"), "---------"));
        m.put("changelog-unreadable", r -> mode(r.resolve(".hg/store/00changelog.i"), "---------"));
        m.put("changelog-garbage", r -> garbage(r.resolve(".hg/store/00changelog.i")));
        m.put("changelog-truncated", r -> truncate(r.resolve(".hg/store/00changelog.i"), 7));
        m.put("manifest-unreadable", r -> mode(r.resolve(".hg/store/00manifest.i"), "---------"));
        m.put("manifest-garbage", r -> garbage(r.resolve(".hg/store/00manifest.i")));
        m.put("manifest-missing", r -> Files.delete(r.resolve(".hg/store/00manifest.i")));
        m.put("data-unreadable", r -> mode(r.resolve(".hg/store/data"), "---------"));
        m.put("data-gone", r -> {
            try (Stream<Path> s = Files.walk(r.resolve(".hg/store/data"))) {
                s.filter(Files::isRegularFile).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
        });
        m.put("phaseroots-garbage", r -> garbage(r.resolve(".hg/store/phaseroots")));
        m.put("phaseroots-dir", r -> {
            Files.deleteIfExists(r.resolve(".hg/store/phaseroots"));
            Files.createDirectory(r.resolve(".hg/store/phaseroots"));
        });
        m.put("bookmarks-dir", r -> {
            Files.deleteIfExists(r.resolve(".hg/bookmarks"));
            Files.createDirectory(r.resolve(".hg/bookmarks"));
        });
        m.put("obsstore-garbage", r -> garbage(r.resolve(".hg/store/obsstore")));
        m.put("store-readonly", r -> mode(r.resolve(".hg/store"), "r-xr-xr-x"));
        m.put("store-closed", r -> mode(r.resolve(".hg/store"), "---------"));
        m.put("hg-closed", r -> mode(r.resolve(".hg"), "---------"));
        m.put("journal-left", r -> write(r.resolve(".hg/store/journal"), "data/a.i\0" + "0\n"));
        m.put("lock-held", r -> {
            write(r.resolve(".hg/hgrc"), "\n[ui]\ntimeout = 1\n");
            Files.createSymbolicLink(r.resolve(".hg/store/lock"), Path.of("secrethost:" + ProcessHandle.current().pid()));
        });
        m.put("hook-python-path", r -> write(r.resolve(".hg/hgrc"),
                "\n[hooks]\npretxnchangegroup.z = python:" + r.resolve("hooks.py") + ":f\nprepushkey.z = python:" + r.resolve("h.py") + ":f\n"
                + "preoutgoing.z = python:" + r.resolve("o.py") + ":f\n"));
        m.put("hook-fails", r -> write(r.resolve(".hg/hgrc"),
                "\n[hooks]\npretxnchangegroup.z = false\nprepushkey.z = false\npreoutgoing.z = false\n"));
        m.put("hg-gone", r -> Files.move(r.resolve(".hg"), r.resolveSibling("moved-hg")));
        return m;
    }

    private static void restore(Path dir) throws IOException {
        // Restore permissions, outermost directory first, so the test folder can be deleted
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isSymbolicLink(p)) {
                    Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(Files.isDirectory(p) ? "rwxr-xr-x" : "rw-r--r--"));
                    if (Files.isDirectory(p)) {
                        restore(p);
                    }
                }
            }
        }
    }

    private record Req(String method, String target, byte[] body, Map<String, String> headers) {}

    private static final String ZERO = "0".repeat(40);
    private static final String OID = "a".repeat(64);

    /** A genuine push body (bundle2 and bundle1 forms) built by adding one commit to a copy of the reference repository, together with that commit's parent node. */
    private record Push(byte[] bundle2, byte[] bundle1, String tip) {}

    private static Push push;

    private static synchronized Push push() throws Exception {
        if (push == null) {
            try (ServerFixture fx = ServerFixture.linear()) {
                Path r = fx.repo;
                String tip = hg(r, "log", "-r", "tip", "-T", "{node}").strip();
                hg(r, "update", "-q", "-C", "-r", tip);
                Files.writeString(r.resolve("pushed"), "p\n");
                hg(r, "commit", "-q", "-A", "-m", "p", "-u", "t", "-d", "0 0", "pushed");
                Path b2 = fx.work.resolve("b2");
                Path b1 = fx.work.resolve("b1");
                hg(r, "bundle", "-q", "-t", "none-v2", "-r", ".", "--base", tip, b2.toString());
                hg(r, "bundle", "-q", "-t", "none-v1", "-r", ".", "--base", tip, b1.toString());
                push = new Push(Files.readAllBytes(b2), Files.readAllBytes(b1), tip);
            }
        }
        return push;
    }

    private static String hg(Path dir, String... args) throws Exception {
        io.github.search5.hg4j.internal.TestHg.Out o = io.github.search5.hg4j.internal.TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private static List<Req> requests() throws Exception {
        List<Req> out = new ArrayList<>();
        for (byte[] body : new byte[][] {push().bundle2(), push().bundle1()}) {
            out.add(new Req("POST", "?cmd=unbundle&heads=666f726365", body, Map.of("Content-Type", "application/mercurial-0.1")));
        }
        out.add(new Req("POST", "?cmd=pushkey&namespace=bookmarks&key=k&old=&new=" + push().tip(), new byte[0], Map.of()));
        out.add(new Req("POST", "?cmd=pushkey&namespace=phases&key=" + push().tip() + "&old=1&new=0", new byte[0], Map.of()));
        for (String c : new String[] {"capabilities", "heads", "branchmap", "stream_out", "clonebundles", "clonebundles_manifest",
            "listkeys&namespace=namespaces", "listkeys&namespace=bookmarks", "listkeys&namespace=phases", "lookup&key=tip",
            "known&nodes=" + ZERO, "between&pairs=" + ZERO + "-" + ZERO, "branches&nodes=" + ZERO,
            "getbundle&bundlecaps=HG20%2Cbundle2%3DHG20%250Achangegroup%253D01%252C02&cg=1&common=" + ZERO + "&phases=1&bookmarks=1",
            "getbundle&bundlecaps=HG20%2Cbundle2%3DHG20%250Astream%253Dv2&cg=0&stream=1&common=" + ZERO,
            "getbundle&common=" + ZERO, "changegroup&roots=" + ZERO, "changegroupsubset&bases=" + ZERO + "&heads=",
            "batch&cmds=heads%20%3Bknown%20nodes%3D%3Blistkeys%20namespace%3Dphases",
            "statlfile&sha=" + "b".repeat(40), "getlfile&sha=" + "b".repeat(40), "lheads", "pullbundles"}) {
            out.add(new Req("GET", "?cmd=" + c, null, Map.of()));
        }
        out.add(new Req("POST", "?cmd=pushkey&namespace=bookmarks&key=k&old=&new=" + ZERO, new byte[0], Map.of()));
        out.add(new Req("POST", "?cmd=unbundle&heads=666f726365", "HG20\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1),
                Map.of("Content-Type", "application/mercurial-0.1")));
        out.add(new Req("POST", "?cmd=unbundle&heads=666f726365", "HG10UN\0\0\0\0\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1),
                Map.of("Content-Type", "application/mercurial-0.1")));
        out.add(new Req("POST", "?cmd=putlfile&sha=" + "b".repeat(40), "x".getBytes(StandardCharsets.UTF_8), Map.of()));
        String lfs = "{\"operation\":\"download\",\"objects\":[{\"oid\":\"" + OID + "\",\"size\":1}]}";
        Map<String, String> lh = Map.of("Accept", "application/vnd.git-lfs+json", "Content-Type", "application/vnd.git-lfs+json");
        out.add(new Req("POST", ".git/info/lfs/objects/batch", lfs.getBytes(StandardCharsets.UTF_8), lh));
        out.add(new Req("POST", ".git/info/lfs/objects/batch", lfs.replace("download", "upload").getBytes(StandardCharsets.UTF_8), lh));
        out.add(new Req("GET", ".hg/lfs/objects/" + OID, null, Map.of()));
        out.add(new Req("PUT", ".hg/lfs/objects/" + OID, "x".getBytes(StandardCharsets.UTF_8), Map.of()));
        return out;
    }

    private static void check(String what, String text, Path dir) {
        assertThat(text).as(what).doesNotContain(dir.toString(), dir.getFileName().toString(), "secrethost");
        for (String f : FORBIDDEN) {
            assertThat(text).as(what).doesNotContain(f);
        }
    }

    @Test
    void http_의_답에_서버_경로와_내부_정보가_없다() throws Exception {
        boolean pushed = false;
        List<String> leaks = new ArrayList<>();
        HttpClient client = HttpClient.newHttpClient();
        for (String lfsKind : new String[] {"plain", "lfs"}) {
            for (Map.Entry<String, Damage> d : damages().entrySet()) {
                ContainerFx.Maker maker = (app, base, hl) -> ContainerHost.tomcat(app, base, hl);
                try (ContainerFx fx = lfsKind.equals("lfs") ? ContainerFx.lfs(maker) : ContainerFx.linear(maker, null, 0)) {
                    d.getValue().apply(fx.repo);
                    try {
                        for (Req r : requests()) {
                            for (String user : new String[] {null, "u"}) {
                                String what = lfsKind + " " + d.getKey() + " " + user + " " + r.method() + " " + r.target();
                                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(fx.url() + r.target()))
                                        .timeout(Duration.ofSeconds(8))
                                        .method(r.method(), r.body() == null ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofByteArray(r.body()));
                                r.headers().forEach(b::header);
                                if (user != null) {
                                    b.header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("u:pw".getBytes()));
                                }
                                try {
                                    HttpResponse<byte[]> res = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                                    String text = res.statusCode() + " " + res.headers().map() + "\n"
                                            + new String(res.body(), StandardCharsets.ISO_8859_1);
                                    check(what, text.replace(fx.url(), ""), fx.dir);
                                    if (d.getKey().equals("none") && lfsKind.equals("plain") && r.body() == push().bundle2() && user != null) {
                                        pushed = text.contains("adding changesets");
                                    }
                                } catch (AssertionError e) {
                                    leaks.add(e.getMessage().substring(0, Math.min(600, e.getMessage().length())));
                                } catch (java.net.http.HttpTimeoutException e) {
                                    leaks.add("응답 없음(8초): " + what);
                                } catch (IOException e) {
                                    // A dropped response is not a leak
                                }
                            }
                        }
                    } finally {
                        if (Files.exists(fx.dir.resolve("moved-hg"))) {
                            Files.move(fx.dir.resolve("moved-hg"), fx.repo.resolve(".hg"));
                        }
                        restore(fx.dir);
                    }
                }
            }
        }
        assertThat(leaks).isEmpty();
        assertThat(pushed).as("성한 저장소는 진짜 push 몸통을 받는다(요청이 저장소까지 닿는지의 확인)").isTrue();
    }

    @Test
    void ssh_의_두_흐름에_서버_경로와_내부_정보가_없다() throws Exception {
        List<String> leaks = new ArrayList<>();
        List<String> sessions = List.of("hello\n", "heads\n", "branchmap\n", "capabilities\n", "stream_out\n",
                "listkeys\nnamespace 9\nbookmarks", "lookup\nkey 3\ntip",
                "getbundle\n* 2\nbundlecaps 4\nHG20common 40\n" + ZERO,
                "unbundle\nheads 10\n666f7263654\n0\n",
                "unbundle\nheads 10\n666f72636512\nHG20\0\0\0\0\0\0\0\0" + "0\n",
                "pushkey\nnamespace 9\nbookmarkskey 1\nkold 0\nnew 40\n" + ZERO,
                "protocaps\ncaps 0\n", "putlfile\nsha 40\n" + "b".repeat(40) + "1\nx0\n", "getlfile\nsha 40\n" + "b".repeat(40),
                "statlfile\nsha 40\n" + "b".repeat(40), "clonebundles\n", "clonebundles_manifest\n");
        String body = new String(push().bundle2(), StandardCharsets.ISO_8859_1);
        sessions = new ArrayList<>(sessions);
        sessions.add("unbundle\nheads 10\n666f726365" + body.length() + "\n" + body + "0\n");
        sessions.add("pushkey\nnamespace 9\nbookmarkskey 1\nkold 0\nnew 40\n" + push().tip());
        for (Map.Entry<String, Damage> d : damages().entrySet()) {
            try (ServerFixture fx = ServerFixture.linear()) {
                d.getValue().apply(fx.repo);
                try {
                    for (String s : sessions) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        ByteArrayOutputStream err = new ByteArrayOutputStream();
                        try {
                            HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build()
                                    .handle(new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1)), out, err, false);
                        } catch (IOException e) {
                            // An I/O error thrown to the embedding application never reaches the client
                        }
                        try {
                            check(d.getKey() + " " + s.replace('\n', '|'), out.toString(StandardCharsets.ISO_8859_1) + "\n--\n"
                                    + err.toString(StandardCharsets.ISO_8859_1), fx.work);
                        } catch (AssertionError e) {
                            leaks.add(e.getMessage().substring(0, Math.min(600, e.getMessage().length())));
                        }
                    }
                } finally {
                    if (Files.exists(fx.work.resolve("moved-hg"))) {
                        Files.move(fx.work.resolve("moved-hg"), fx.repo.resolve(".hg"));
                    }
                    restore(fx.work);
                }
            }
        }
        assertThat(leaks).isEmpty();
    }
}
