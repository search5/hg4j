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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Checks, against a real hg server behind a front end that applies Basic authentication (nginx, image {@code nginx:alpine},
 * unprivileged), whether credentials are sent for wire commands, the LFS batch and its href, and {@code getlfile}, and that they are
 * not sent to a different origin (a second nginx). The hg server listens only on the docker bridge address.
 */
@Tag("serial")
class AuthProxyDockerTest {
    private static final String NGINX = "nginx:alpine";
    /** {@code u:pw1234}. */
    private static final String BASIC = "Basic dTpwdzEyMzQ=";
    private static final List<Process> SERVERS = new ArrayList<>();
    private static Path work;
    private static DockerEnv.Box front;
    private static DockerEnv.Box other;
    private static String gateway;
    private static int lfsPort;
    private static int largePort;
    private static int seq;

    @BeforeAll
    static void up() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("auth");
        gateway = DockerEnv.ok(DockerEnv.docker("network", "inspect", "-f", "{{(index .IPAM.Config 0).Gateway}}", "bridge")).out().strip();
        Path lfs = work.resolve("lfs");
        EnvRepos.hg(work, "init", lfs.toString());
        Files.writeString(lfs.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = **.bin\n[experimental]\nlfs.serve = true\n");
        Files.write(lfs.resolve("a.bin"), "lfs object one\n".repeat(100).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        EnvRepos.hg(work, "-R", lfs.toString(), "add", lfs.resolve("a.bin").toString());
        EnvRepos.hg(work, "-R", lfs.toString(), "commit", "-m", "lfs", "-u", "t", "-d", "0 0");
        Path large = work.resolve("large");
        EnvRepos.hg(work, "init", large.toString());
        Files.writeString(large.resolve(".hg/hgrc"), "[extensions]\nlargefiles =\n");
        Files.write(large.resolve("b.dat"), "large object two\n".repeat(100).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        EnvRepos.hg(work, "-R", large.toString(), "add", "--large", large.resolve("b.dat").toString());
        EnvRepos.hg(work, "-R", large.toString(), "commit", "-m", "large", "-u", "t", "-d", "0 0");
        lfsPort = serve(lfs);
        largePort = serve(large);
        front = new DockerEnv.Box(NGINX, List.of());
        other = new DockerEnv.Box(NGINX, List.of());
    }

    private static int serve(Path repo) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(io.github.search5.hg4j.api.RemoteFixtures.tethered(
                List.of("/usr/bin/hg", "-R", repo.toString(), "serve", "-a", gateway, "-p", "0", "--print-url")))
                .redirectErrorStream(true);
        pb.environment().put("HGRCPATH", "");
        Process p = pb.start();
        SERVERS.add(p);
        return io.github.search5.hg4j.api.RemoteFixtures.printedPort(p);
    }

    @AfterAll
    static void down() throws Exception {
        for (Process p : SERVERS) {
            io.github.search5.hg4j.api.RemoteFixtures.stopTethered(p);
        }
        for (DockerEnv.Box box : new DockerEnv.Box[] {front, other}) {
            if (box != null) {
                box.close();
            }
        }
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    /** Rewrites the nginx configuration. Port 80 is the LFS repository and 81 the largefiles repository. The log records {@code Authorization} and the request line. */
    private static void configure(DockerEnv.Box box, boolean auth, String lfsExtra, String largeExtra) throws Exception {
        Files.writeString(work.resolve("htpasswd"), "u:{PLAIN}pw1234\n");
        String guard = auth ? "auth_basic r; auth_basic_user_file /etc/nginx/htpasswd; " : "";
        StringBuilder c = new StringBuilder("log_format seen '$http_authorization|$request';\n");
        for (String[] s : new String[][] {{"80", String.valueOf(lfsPort), lfsExtra}, {"81", String.valueOf(largePort), largeExtra}}) {
            c.append("server { listen ").append(s[0]).append("; access_log /tmp/seen.log seen; ").append(guard).append(s[2])
                    .append(" location / { proxy_set_header Host $http_host; proxy_pass http://").append(gateway).append(':')
                    .append(s[1]).append("; } }\n");
        }
        Files.writeString(work.resolve("site.conf"), c);
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("site.conf").toString(), box.name + ":/etc/nginx/conf.d/default.conf"));
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("htpasswd").toString(), box.name + ":/etc/nginx/htpasswd"));
        box.sh("chmod 644 /etc/nginx/htpasswd /etc/nginx/conf.d/default.conf; nginx -s reload 2>/dev/null || nginx; sleep 1; : > /tmp/seen.log");
    }

    private static List<String> seen(DockerEnv.Box box) throws Exception {
        return box.sh("cat /tmp/seen.log").lines().toList();
    }

    private record Fetch(String result, boolean object) {}

    private static Fetch ours(String url, String subdir) throws Exception {
        Path repo = work.resolve("o" + seq++);
        EnvRepos.hg(work, "init", repo.toString());
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow(front.ip()).allow(other.ip()).build()).build();
        String result = "ok";
        try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            hg.pull().setSource(url).setCredentials(Credentials.password("u", "pw1234".toCharArray())).call();
        } catch (HgException e) {
            result = e.kind() + " " + e.getMessage();
        }
        return new Fetch(result, hasFile(repo.resolve(subdir)));
    }

    private static boolean hasFile(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().length() >= 38);
        }
    }

    @Test
    void credentialsReachEveryRequestBehindTheAuthenticatingProxy() throws Exception {
        configure(front, true, "", "");
        Fetch lfs = ours("http://" + front.ip() + "/", ".hg/store/lfs/objects");
        List<String> a = seen(front);
        System.out.println("AUTH lfs " + lfs + "\n" + String.join("\n", a));
        configure(front, true, "", "");
        Fetch large = ours("http://" + front.ip() + ":81/", ".hg/largefiles");
        List<String> b = seen(front);
        System.out.println("AUTH large " + large + "\n" + String.join("\n", b));
        assertThat(lfs).isEqualTo(new Fetch("ok", true));
        assertThat(large).isEqualTo(new Fetch("ok", true));
        assertThat(a).anyMatch(l -> l.contains("/objects/batch")).anyMatch(l -> l.contains("GET /.hg/lfs/objects/"));
        assertThat(b).anyMatch(l -> l.contains("getlfile"));
        // only requests before the first 401 may lack credentials
        assertThat(Stream.concat(a.stream(), b.stream()).filter(l -> l.contains("/objects/") || l.contains("getlfile")))
                .allMatch(l -> l.startsWith(BASIC + "|"));
    }

    @Test
    void redirectsToAnotherOriginDoNotCarryTheCredentials() throws Exception {
        String to = "return 307 http://" + other.ip();
        record Case(String name, String lfs, String large, int port, String objects, String mark) {}
        List<Case> cases = List.of(
                new Case("lfs-object", "location /.hg/lfs/objects/ { if ($request_method = GET) { " + to + "$request_uri; } proxy_set_header Host $http_host; proxy_pass UP; }",
                        "", 80, ".hg/store/lfs/objects", "/.hg/lfs/objects/"),
                new Case("lfs-batch", "location = /.git/info/lfs/objects/batch { " + to + "$request_uri; }", "", 80, ".hg/store/lfs/objects", "batch"),
                new Case("getlfile", "", "location / { if ($args ~ cmd=getlfile) { " + to + ":81$request_uri; } proxy_set_header Host $http_host; proxy_pass UP; }",
                        81, ".hg/largefiles", "getlfile"),
                new Case("wire", "location / { if ($args ~ cmd=(batch|getbundle)) { " + to + "$request_uri; } proxy_set_header Host $http_host; proxy_pass UP; }", "", 80, ".hg/store/lfs/objects", "cmd="));
        List<String> leaks = new ArrayList<>();
        for (Case c : cases) {
            configureRaw(front, c.lfs(), c.large());
            configure(other, false, "", "");
            Fetch f = ours("http://" + front.ip() + ":" + c.port() + "/", c.objects());
            List<String> got = seen(other);
            System.out.println("AUTH redirect " + c.name() + " " + f + "\n  front " + seen(front) + "\n  other " + got);
            got.stream().filter(l -> !l.startsWith("-|")).forEach(l -> leaks.add(c.name() + " " + l));
        }
        assertThat(leaks).isEmpty();
    }

    /** A setup where the href in the batch response points to a different origin (the front end rewrites {@code Host}): compares what that origin receives with hg. */
    @Test
    void anHrefOnAnotherOriginGetsNoMoreThanHgSends() throws Exception {
        String rewrite = "location = /.git/info/lfs/objects/batch { proxy_set_header Host " + other.ip() + "; proxy_pass http://" + gateway + ":"
                + lfsPort + "; }";
        configure(front, true, rewrite, "");
        configure(other, false, "", "");
        Fetch f = ours("http://" + front.ip() + "/", ".hg/store/lfs/objects");
        List<String> mine = seen(other);
        configure(other, false, "", "");
        Path clone = work.resolve("hgclone" + seq++);
        DockerEnv.Run r = DockerEnv.hg(work, "--config", "extensions.lfs=", "--config", "lfs.usercache=" + work.resolve("usercache" + seq),
                "--config", "auth.x.prefix=http://" + front.ip(), "--config", "auth.x.username=u", "--config", "auth.x.password=pw1234",
                "clone", "http://" + front.ip() + "/", clone.toString());
        List<String> theirs = seen(other);
        System.out.println("AUTH href ours " + f + " " + mine + "\n  hg " + r.code() + " " + r.all().strip() + " " + theirs);
        if (mine.stream().anyMatch(l -> !l.startsWith("-|"))) {
            assertThat(theirs).anyMatch(l -> !l.startsWith("-|"));
        }
    }

    /** A configuration that has its own {@code location /} is used instead of the default {@code location /}. */
    private static void configureRaw(DockerEnv.Box box, String lfs, String large) throws Exception {
        Files.writeString(work.resolve("htpasswd"), "u:{PLAIN}pw1234\n");
        StringBuilder c = new StringBuilder("log_format seen '$http_authorization|$request';\n");
        for (String[] s : new String[][] {{"80", String.valueOf(lfsPort), lfs}, {"81", String.valueOf(largePort), large}}) {
            String up = "http://" + gateway + ":" + s[1];
            String body = s[2].replace("UP", up);
            if (!body.contains("location / ")) {
                body += " location / { proxy_set_header Host $http_host; proxy_pass " + up + "; }";
            }
            c.append("server { listen ").append(s[0]).append("; access_log /tmp/seen.log seen; auth_basic r;")
                    .append(" auth_basic_user_file /etc/nginx/htpasswd; ").append(body).append(" }\n");
        }
        Files.writeString(work.resolve("site.conf"), c);
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("site.conf").toString(), box.name + ":/etc/nginx/conf.d/default.conf"));
        DockerEnv.ok(DockerEnv.docker("cp", work.resolve("htpasswd").toString(), box.name + ":/etc/nginx/htpasswd"));
        box.sh("chmod 644 /etc/nginx/htpasswd /etc/nginx/conf.d/default.conf; nginx -t && (nginx -s reload 2>/dev/null || nginx); sleep 1; : > /tmp/seen.log");
    }
}
