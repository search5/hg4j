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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Compares with real hg: different https hosts (three nginx containers a, b and old, and one server container behind them, all with
 * different IPs) and a real reverse proxy that terminates TLS (nginx, image {@code nginx:alpine}). Covers the per-host {@code
 * [hostsecurity]} rules after a redirect, our server behind a proxy, a server that offers only a low protocol version, and the success
 * path of the system trust store.
 */
@Tag("serial")
class TlsProxyDockerTest {
    private static final String NGINX = "nginx:alpine";
    private static Path work;
    private static DockerEnv.Box backend;
    private static DockerEnv.Box b;
    private static DockerEnv.Box a;
    private static DockerEnv.Box old;
    private static int seq;

    @BeforeAll
    static void up() throws Exception {
        DockerEnv.assume();
        work = DockerEnv.workDir("tls");
        Path src = EnvRepos.linear(work, "src");
        List<String> opts = new ArrayList<>(DockerEnv.cpMount());
        opts.addAll(List.of("-v", src + ":/seed:ro"));
        backend = new DockerEnv.Box(DockerEnv.JRE, opts, "sh", "-c", "cp -r /seed /tmp/r && exec " + DockerEnv.probe("serve /tmp/r 8000"));
        backend.await("READY");
        b = new DockerEnv.Box(NGINX, List.of());
        a = new DockerEnv.Box(NGINX, List.of());
        old = new DockerEnv.Box(NGINX, List.of());
        String proxy = "client_max_body_size 0; location / { proxy_pass http://" + backend.ip() + ":8000; proxy_set_header Host $http_host; }";
        tls(b, "b", "TLSv1.2 TLSv1.3", proxy);
        tls(a, "a", "TLSv1.2 TLSv1.3", "location / { return 302 https://" + b.ip() + "$request_uri; }");
        tls(old, "old", "TLSv1.2", proxy);
        Files.writeString(work.resolve("both.pem"), pem("a") + pem("b"));
    }

    private static void openssl(String... args) throws Exception {
        List<String> c = new ArrayList<>(List.of("openssl"));
        c.addAll(List.of(args));
        DockerEnv.ok(DockerEnv.run(60, c));
    }

    private static String pem(String name) throws Exception {
        return Files.readString(work.resolve(name + "-ca.pem"));
    }

    /** Creates a server certificate with the container IP as SAN (a different CA per server) and starts nginx. */
    private static void tls(DockerEnv.Box box, String name, String protocols, String body) throws Exception {
        String ip = box.ip();
        String w = work + "/" + name;
        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=ca-" + name, "-keyout", w + "-ca.key",
                "-out", w + "-ca.pem", "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign");
        Files.writeString(Path.of(w + ".ext"), "subjectAltName=IP:" + ip + "\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n");
        // hg 7.2 looks at the CN rather than the IP SAN (observed), so the IP is put in the CN as well
        openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=" + ip, "-keyout", w + ".key", "-out", w + ".csr");
        openssl("x509", "-req", "-days", "2", "-in", w + ".csr", "-CA", w + "-ca.pem", "-CAkey", w + "-ca.key", "-CAcreateserial",
                "-out", w + ".pem", "-extfile", w + ".ext");
        Files.writeString(Path.of(w + ".conf"), "server { listen 443 ssl; ssl_certificate /etc/nginx/s.pem; ssl_certificate_key /etc/nginx/s.key;"
                + " ssl_protocols " + protocols + "; " + body + " }\n");
        DockerEnv.ok(DockerEnv.docker("cp", w + ".pem", box.name + ":/etc/nginx/s.pem"));
        DockerEnv.ok(DockerEnv.docker("cp", w + ".key", box.name + ":/etc/nginx/s.key"));
        DockerEnv.ok(DockerEnv.docker("cp", w + ".conf", box.name + ":/etc/nginx/conf.d/default.conf"));
        box.sh("nginx");
    }

    @AfterAll
    static void down() throws Exception {
        for (DockerEnv.Box box : new DockerEnv.Box[] {a, b, old, backend}) {
            if (box != null) {
                box.close();
            }
        }
        if (work != null) {
            DockerEnv.delete(work);
        }
    }

    private static String pin(String name) throws Exception {
        try (var in = Files.newInputStream(work.resolve(name + ".pem"))) {
            byte[] der = CertificateFactory.getInstance("X.509").generateCertificate(in).getEncoded();
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
        }
    }

    private record Outcome(boolean hg, boolean ours, String detail) {}

    private static Outcome pull(String url, String hgrc) throws Exception {
        Path theirs = work.resolve("h" + seq);
        Path ours = work.resolve("o" + (seq++));
        EnvRepos.hg(work, "init", theirs.toString());
        EnvRepos.hg(work, "init", ours.toString());
        Files.writeString(theirs.resolve(".hg/hgrc"), hgrc);
        Files.writeString(ours.resolve(".hg/hgrc"), hgrc);
        DockerEnv.Run r = DockerEnv.hg(work, "-R", theirs.toString(), "pull", url);
        var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow(a.ip()).allow(b.ip()).allow(old.ip()).build()).build();
        String mine = "ok";
        try (Hg hg = Hg.open(ours, OpenOptions.defaults().environment(env))) {
            hg.pull().setSource(url).call();
        } catch (HgException e) {
            mine = e.kind() + " " + e.getMessage();
        }
        return new Outcome(r.code() == 0, mine.equals("ok"), "hg[" + r.code() + " " + r.err().strip().replace('\n', ' ') + "] ours[" + mine + "]");
    }

    @Test
    void perHostRulesApplyAfterARedirectToAnotherHttpsHost() throws Exception {
        String ha = a.ip();
        String hb = b.ip();
        String h = "[hostsecurity]\n";
        List<String[]> cases = List.of(
                new String[] {"pins-both", h + ha + ":fingerprints = " + pin("a") + "\n" + hb + ":fingerprints = " + pin("b") + "\n"},
                new String[] {"pin-first-only", h + ha + ":fingerprints = " + pin("a") + "\n"},
                new String[] {"second-pinned-with-first", h + ha + ":fingerprints = " + pin("a") + "\n" + hb + ":fingerprints = " + pin("a") + "\n"},
                new String[] {"files-each", h + ha + ":verifycertsfile = " + work.resolve("a-ca.pem") + "\n" + hb + ":verifycertsfile = "
                        + work.resolve("b-ca.pem") + "\n"},
                new String[] {"files-swapped", h + ha + ":verifycertsfile = " + work.resolve("b-ca.pem") + "\n" + hb + ":verifycertsfile = "
                        + work.resolve("a-ca.pem") + "\n"},
                new String[] {"cacerts-both", "[web]\ncacerts = " + work.resolve("both.pem") + "\n"},
                new String[] {"cacerts-first", "[web]\ncacerts = " + work.resolve("a-ca.pem") + "\n"});
        List<String> diffs = new ArrayList<>();
        for (String[] c : cases) {
            Outcome o = pull("https://" + ha + "/", c[1]);
            System.out.println("TLS redirect " + c[0] + ": " + o.detail());
            if (o.hg() != o.ours()) {
                diffs.add(c[0] + " " + o.detail());
            }
        }
        assertThat(diffs).isEmpty();
    }

    @Test
    void minimumProtocolAgainstATls12OnlyServer() throws Exception {
        String ca = "[web]\ncacerts = " + work.resolve("old-ca.pem") + "\n";
        Outcome ok = pull("https://" + old.ip() + "/", ca + "[hostsecurity]\nminimumprotocol = tls1.2\n");
        Outcome tooLow = pull("https://" + old.ip() + "/", ca + "[hostsecurity]\nminimumprotocol = tls1.3\n");
        Outcome perHost = pull("https://" + old.ip() + "/", ca + "[hostsecurity]\n" + old.ip() + ":minimumprotocol = tls1.3\n");
        System.out.println("TLS min " + ok.detail() + "\n" + tooLow.detail() + "\n" + perHost.detail());
        assertThat(ok.hg()).isTrue();
        assertThat(ok.ours()).isTrue();
        assertThat(tooLow.hg() || tooLow.ours() || perHost.hg() || perHost.ours()).isFalse();
    }

    @Test
    void cloneAndPushThroughTheTerminatingProxyToOurPlainHttpServer() throws Exception {
        String cfg = "web.cacerts=" + work.resolve("b-ca.pem");
        Path c = work.resolve("proxyclient");
        EnvRepos.hg(work, "--config", cfg, "clone", "https://" + b.ip() + "/", c.toString());
        EnvRepos.commit(work, c, "via-proxy", 3_000_000, 5);
        String out = EnvRepos.hg(work, "--config", cfg, "-R", c.toString(), "push", "https://" + b.ip() + "/");
        assertThat(out).contains("added 1 changesets");
        EnvRepos.hg(work, "--config", cfg, "clone", "--stream", "https://" + b.ip() + "/", work.resolve("streamed").toString());
        Outcome o = pull("https://" + b.ip() + "/", "[web]\ncacerts = " + work.resolve("b-ca.pem") + "\n");
        assertThat(o.ours()).as(o.detail()).isTrue();
    }

    @Test
    void theSystemTrustStoreAcceptsAnInstalledAuthority() throws Exception {
        List<String> opts = new ArrayList<>(DockerEnv.cpMount());
        String url = "https://" + b.ip() + "/";
        try (DockerEnv.Box client = new DockerEnv.Box(EtcConfigDockerTest.IMAGE, opts)) {
            DockerEnv.ok(DockerEnv.docker("cp", work.resolve("b-ca.pem").toString(), client.name + ":/tmp/ca.crt"));
            client.sh("hg init /tmp/before && hg init /tmp/after && hg init /tmp/hg");
            assertThat(client.sh(DockerEnv.probe("pull /tmp/before " + url))).contains("pull: ").doesNotContain("pull: OK");
            assertThat(client.exec(null, "hg -R /tmp/hg pull " + url).code()).isNotZero();
            client.sh("keytool -importcert -noprompt -cacerts -storepass changeit -alias envca -file /tmp/ca.crt"
                    + " && cp /tmp/ca.crt /usr/local/share/ca-certificates/envca.crt && update-ca-certificates");
            String ours = client.sh(DockerEnv.probe("pull /tmp/after " + url));
            DockerEnv.Run theirs = client.exec(null, "hg -R /tmp/hg pull " + url);
            System.out.println("TLS system store: ours " + ours.strip() + " | hg " + theirs.code() + " " + theirs.all().strip());
            assertThat(ours).contains("pull: OK");
            assertThat(theirs.code()).isZero();
        }
    }
}
