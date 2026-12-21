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
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code HgHttpServer} over TLS (S06 section 12): on TLS connections of real Tomcat 11 and Jetty 12, {@code isSecure()} is true, so
 * writes succeed even with {@code push_ssl} (true by default), writes over a plain connection get {@code 403 ssl required}, and
 * {@code X-Forwarded-Proto} behind a proxy is ignored (S09 section 12: only the request scheme and {@code Host} count). The client is a real hg 7.2.
 */
class S06TlsServerTest {
    private static final String ALICE = "Basic " + Base64.getEncoder().encodeToString("alice:pw".getBytes(StandardCharsets.UTF_8));

    private static String hgText(S06Scenes.Run r) {
        return r.out() + r.err();
    }

    private static void commitNew(TlsFx fx, Path clone, String name) throws Exception {
        Files.writeString(clone.resolve(name), name + "\n");
        S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, clone, "-R", clone.toString(), "commit", "-Am", name, "-d", "0 0", "-q");
        assertThat(r.code()).as(hgText(r)).isZero();
    }

    private void pushSsl(boolean jetty) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (TlsFx fx = TlsFx.open(jetty)) {
            List<String> tls = List.of("--config", "web.cacerts=" + fx.caPem);
            Path one = fx.dir.resolve("one");
            // clone, push and identify over TLS (the real hg verifies the certificate)
            S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, argv(tls, "clone", fx.tlsUrl("alice"), one.toString()));
            assertThat(r.code()).as(hgText(r)).isZero();
            assertThat(hgText(r)).contains("added 5 changesets");
            commitNew(fx, one, "tls1");
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, one, argv(tls, "-R", one.toString(), "push", "-f", fx.tlsUrl("alice")));
            assertThat(r.code()).as(hgText(r)).isZero();
            assertThat(hgText(r)).contains("added 1 changesets");
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, argv(tls, "identify", fx.tlsUrl("alice")));
            assertThat(r.code()).as(hgText(r)).isZero();
            // an unknown CA is refused by the real hg too (confirms that our server's certificate chains only to this test's CA)
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, argv(List.of("--config", "web.cacerts=" + fx.otherCaPem), "identify", fx.tlsUrl("alice")));
            assertThat(r.code()).as(hgText(r)).isNotZero();
            // writes over a plain connection get 403 because of push_ssl, while reads work
            commitNew(fx, one, "plain1");
            String before = S06Scenes.stateHash(fx.repo);
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, one, "-R", one.toString(), "push", "-f", fx.plainUrl("alice"));
            assertThat(r.code()).as(hgText(r)).isNotZero();
            assertThat(hgText(r)).contains("abort: HTTP Error 403");
            assertThat(S06Scenes.stateHash(fx.repo)).as("거절된 쓰기 뒤 저장소 불변").isEqualTo(before);
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "identify", fx.plainUrl("alice"));
            assertThat(r.code()).as(hgText(r)).isZero();
            // a plain connection is not a secure connection even when proxy headers are sent
            RawHttp.Response w = RawHttp.send(fx.host.plainPort(), "POST", "/?cmd=unbundle",
                    List.of(new String[] {"Authorization", ALICE}, new String[] {"X-Forwarded-Proto", "https"},
                            new String[] {"Forwarded", "proto=https"}, new String[] {"X-Forwarded-Ssl", "on"},
                            new String[] {"Content-Type", "application/mercurial-0.1"}),
                    new byte[0]);
            assertThat(w.status()).isEqualTo(403);
            assertThat(w.text()).isEqualTo("0\nssl required\n");
            assertThat(fx.app.failures).isEmpty();
        }
    }

    private static String[] argv(List<String> first, String... rest) {
        java.util.ArrayList<String> a = new java.util.ArrayList<>(first);
        a.addAll(List.of(rest));
        return a.toArray(new String[0]);
    }

    @Test
    void tomcatPushSslAllowsWritesOnlyOverTls() throws Exception {
        pushSsl(false);
    }

    @Test
    void jettyPushSslAllowsWritesOnlyOverTls() throws Exception {
        pushSsl(true);
    }

    private void pushSslOff(boolean jetty) throws Exception {
        assumeThat(Files.isExecutable(Path.of(S06Scenes.HG))).isTrue();
        try (TlsFx fx = TlsFx.open(jetty, TlsFx.DEFAULT_SANS, null, TlsFx.RC_PLAIN_PUSH, false)) {
            Path one = fx.dir.resolve("one");
            S06Scenes.Run r = ContainerFx.hg(S06Scenes.HG, fx.dir, fx.dir, "clone", fx.plainUrl("alice"), one.toString());
            assertThat(r.code()).as(hgText(r)).isZero();
            commitNew(fx, one, "p1");
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, one, "-R", one.toString(), "push", "-f", fx.plainUrl("alice"));
            assertThat(r.code()).as(hgText(r)).isZero();
            assertThat(hgText(r)).contains("added 1 changesets");
            commitNew(fx, one, "t1");
            r = ContainerFx.hg(S06Scenes.HG, fx.dir, one, argv(List.of("--config", "web.cacerts=" + fx.caPem), "-R", one.toString(), "push", "-f",
                    fx.tlsUrl("alice")));
            assertThat(r.code()).as(hgText(r)).isZero();
        }
    }

    @Test
    void tomcatPushSslFalseAllowsPlainWrites() throws Exception {
        pushSslOff(false);
    }

    @Test
    void jettyPushSslFalseAllowsPlainWrites() throws Exception {
        pushSslOff(true);
    }
}
