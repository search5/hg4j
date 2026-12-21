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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgAddressRejectedException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 우리 pull 클라이언트의 HTTPS 와 proxy 설정 읽기(S08 R-17): {@code web.cacerts}, {@code [hostsecurity]}(fingerprints, verifycertsfile,
 * minimumprotocol), {@code [http_proxy]}(host, no, user, passwd). 서버는 실제 Tomcat(한 건은 Jetty)의 TLS 연결이고 인증서는 시험이 만든다.
 */
class S08TlsClientTest {
    private static int pull(TlsFx fx, String url, String hgrc) throws Exception {
        try (Hg c = fx.client(hgrc)) {
            return c.pull().setSource(url).call().newNodes().size();
        }
    }

    private static void assertRefused(Throwable t, String text, TlsFx fx) {
        assertThat(t).isInstanceOf(HgTransportException.class).isNotInstanceOf(HgAddressRejectedException.class);
        assertThat(((HgException) t).kind()).isEqualTo(HgErrorKind.TRANSPORT);
        assertThat(t.getMessage()).contains(text).doesNotContain(fx.dir.toString()).doesNotContain("pw");
    }

    @Test
    void webCacertsTrustsTheSignerOfTheServerCertificate() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThat(pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n")).isEqualTo(5);
            assertThat(fx.app.failures).isEmpty();
        }
    }

    @Test
    void withoutAnyConfigTheSystemStoreIsUsedAndAnUnknownCaIsRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "")).satisfies(t -> assertRefused(t, "not trusted", fx));
        }
    }

    @Test
    void webCacertsWithAnotherCaRefusesAndNeverFallsBackToTheSystemStore() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.otherCaPem + "\n"))
                    .satisfies(t -> assertRefused(t, "not trusted", fx));
        }
    }

    @Test
    void hostNameMismatchIsRefusedEvenWhenTheCaIsTrusted() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false, List.of("DNS:other.example"), null, TlsFx.RC_PUSH_SSL, false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n"))
                    .satisfies(t -> assertRefused(t, "does not match the host name", fx));
        }
    }

    @Test
    void anExpiredCertificateIsRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false, TlsFx.DEFAULT_SANS, null, TlsFx.RC_PUSH_SSL, true)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n"))
                    .satisfies(t -> assertRefused(t, "expired", fx));
        }
    }

    @Test
    void unreadableCaFileIsAConfigErrorWithoutThePathInTheText() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            Path missing = fx.dir.resolve("no-such-secret-dir").resolve("ca.pem");
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + missing + "\n")).isInstanceOf(HgException.class)
                    .satisfies(t -> {
                        assertThat(((HgException) t).kind()).isEqualTo(HgErrorKind.CONFIG);
                        assertThat(t.getMessage()).doesNotContain("no-such-secret-dir").doesNotContain(fx.dir.toString());
                    });
        }
    }

    // ------------------------------------------------------------------ [hostsecurity]

    @Test
    void verifycertsfileOfTheHostReplacesWebCacerts() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            String good = "[hostsecurity]\n127.0.0.1:verifycertsfile = " + fx.caPem + "\n";
            assertThat(pull(fx, fx.tlsUrl(), good)).isEqualTo(5);
            // web.cacerts 가 맞아도 호스트의 verifycertsfile 이 다른 CA 면 그것만 쓰므로 거절
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(),
                    "[web]\ncacerts = " + fx.caPem + "\n[hostsecurity]\n127.0.0.1:verifycertsfile = " + fx.otherCaPem + "\n"))
                    .satisfies(t -> assertRefused(t, "not trusted", fx));
            // 반대로 web.cacerts 가 틀려도 호스트의 verifycertsfile 이 맞으면 성공
            assertThat(pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.otherCaPem + "\n" + good)).isEqualTo(5);
        }
    }

    @Test
    void verifycertsfileOfAnotherHostDoesNotApply() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[hostsecurity]\nexample.org:verifycertsfile = " + fx.caPem + "\n"))
                    .satisfies(t -> assertRefused(t, "not trusted", fx));
        }
    }

    @Test
    void fingerprintPinAcceptsTheExactCertificateWithoutTrustingTheCa() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            String hex = fx.server.sha256();
            assertThat(pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + hex + "\n")).isEqualTo(5);
            String colons = String.join(":", hex.split("(?<=\\G..)"));
            assertThat(pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha1:00, sha256:" + colons.toUpperCase() + "\n"))
                    .isEqualTo(5);
            assertThat(pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha512:" + fx.server.sha512() + "\n")).isEqualTo(5);
        }
    }

    @Test
    void fingerprintMismatchIsRefusedAndWinsOverVerifycertsfile() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            String wrong = fx.otherCa.sha256();
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + wrong
                    + "\n127.0.0.1:verifycertsfile = " + fx.caPem + "\n")).satisfies(t -> assertRefused(t, "fingerprint", fx));
        }
    }

    @Test
    void aFingerprintDoesNotSwitchOffTheHostNameCheck() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false, List.of("DNS:other.example"), null, TlsFx.RC_PUSH_SSL, false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + fx.server.sha256() + "\n"))
                    .satisfies(t -> assertRefused(t, "does not match the host name", fx));
        }
    }

    @Test
    void sha1OnlyFingerprintsAreAConfigError() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[hostsecurity]\n127.0.0.1:fingerprints = sha1:" + fx.server.sha1() + "\n"))
                    .isInstanceOf(HgException.class).satisfies(t -> assertThat(((HgException) t).kind()).isEqualTo(HgErrorKind.CONFIG));
        }
    }

    @Test
    void minimumprotocolDefaultsToTls12AndCanRequire13() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String cacerts = "[web]\ncacerts = ";
        try (TlsFx fx = TlsFx.open(false, TlsFx.DEFAULT_SANS, "TLSv1.2", TlsFx.RC_PUSH_SSL, false)) {
            assertThat(pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n")).isEqualTo(5);
            assertThat(pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n[hostsecurity]\nminimumprotocol = tls1.2\n")).isEqualTo(5);
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n[hostsecurity]\nminimumprotocol = tls1.3\n"))
                    .satisfies(t -> assertRefused(t, "TLS version", fx));
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n[hostsecurity]\n127.0.0.1:minimumprotocol = tls1.3\n"))
                    .satisfies(t -> assertRefused(t, "TLS version", fx));
            // 다른 호스트의 요구는 이 호스트에 적용되지 않는다
            assertThat(pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n[hostsecurity]\nexample.org:minimumprotocol = tls1.3\n")).isEqualTo(5);
        }
        try (TlsFx fx = TlsFx.open(false, TlsFx.DEFAULT_SANS, "TLSv1.3", TlsFx.RC_PUSH_SSL, false)) {
            assertThat(pull(fx, fx.tlsUrl(), cacerts + fx.caPem + "\n[hostsecurity]\nminimumprotocol = tls1.3\n")).isEqualTo(5);
        }
    }

    @Test
    void anUnknownMinimumprotocolValueIsAConfigError() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n[hostsecurity]\nminimumprotocol = tls9\n"))
                    .isInstanceOf(HgException.class).satisfies(t -> assertThat(((HgException) t).kind()).isEqualTo(HgErrorKind.CONFIG));
        }
    }

    // ------------------------------------------------------------------ [http_proxy]

    @Test
    void httpsGoesThroughTheConfiguredProxyWithConnect() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy(null)) {
            String rc = "[web]\ncacerts = " + fx.caPem + "\n[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\nalways = true\n";
            assertThat(pull(fx, fx.tlsUrl(), rc)).isEqualTo(5);
            assertThat(proxy.seen).isNotEmpty().allMatch(s -> s.startsWith("CONNECT 127.0.0.1:" + fx.host.tlsPort() + " "));
        }
    }

    @Test
    void theNoListBypassesTheProxy() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy(null)) {
            String rc = "[web]\ncacerts = " + fx.caPem + "\n[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\nno = example.org, 127.0.0.1\n";
            assertThat(pull(fx, fx.tlsUrl(), rc)).isEqualTo(5);
            assertThat(proxy.seen).isEmpty();
        }
    }

    @Test
    void withoutHttpProxyTheClientConnectsDirectlyAndIgnoresJvmProxyProperties() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy(null)) {
            String old = System.getProperty("https.proxyHost");
            String oldPort = System.getProperty("https.proxyPort");
            System.setProperty("https.proxyHost", "127.0.0.1");
            System.setProperty("https.proxyPort", String.valueOf(proxy.port()));
            try {
                assertThat(pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n")).isEqualTo(5);
            } finally {
                restore("https.proxyHost", old);
                restore("https.proxyPort", oldPort);
            }
            assertThat(proxy.seen).isEmpty();
        }
    }

    private static void restore(String key, String old) {
        if (old == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, old);
        }
    }

    @Test
    void plainHttpThroughTheProxyCarriesTheProxyCredentialsOnlyToTheProxy() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy("pu:ppw")) {
            proxy.aliases.put("hg.invalid:80", new java.net.InetSocketAddress("127.0.0.1", fx.host.plainPort()));
            String rc = "[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\nuser = pu\npasswd = ppw\n";
            assertThat(pull(fx, "http://hg.invalid/", rc)).isEqualTo(5);
            // 첫 요청은 자격 없이 가고 proxy 의 407 에 JDK 인증기가 답한다(proxy 의 407 한 번뿐)
            assertThat(proxy.seen).isNotEmpty().allMatch(s -> s.startsWith("GET http://hg.invalid:80/") || s.equals("407"));
            assertThat(proxy.seen.stream().filter("407"::equals).count()).isEqualTo(1);
            // 틀린 비밀번호는 거절이고, 오류 글에 비밀번호가 없다
            assertThatThrownBy(() -> pull(fx, "http://hg.invalid/", "[http_proxy]\nhost = 127.0.0.1:" + proxy.port()
                    + "\nuser = pu\npasswd = secret-wrong\n")).isInstanceOf(HgTransportException.class)
                    .satisfies(t -> assertThat(t.getMessage()).containsIgnoringCase("proxy").doesNotContain("secret-wrong").doesNotContain("ppw"));
        }
    }

    @Test
    void httpsThroughAnAuthenticatingProxyEitherWorksOrIsRefusedClearlyWithoutLeakingThePassword() throws Exception {
        // JDK HttpClient 는 기본 설정(jdk.http.auth.tunneling.disabledSchemes=Basic)에서 CONNECT 터널의 Basic 인증을 하지 않는다.
        // 그 JVM 전역 속성을 라이브러리가 바꾸지 않으므로 보통은 거절되고, 속성이 풀린 JVM 에서는 성공한다.
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy("pu:ppw")) {
            String rc = "[web]\ncacerts = " + fx.caPem + "\n[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\nuser = pu\npasswd = ppw\n";
            try {
                assertThat(pull(fx, fx.tlsUrl(), rc)).isEqualTo(5);
            } catch (HgTransportException e) {
                assertThat(e.kind()).isEqualTo(HgErrorKind.TRANSPORT);
                assertThat(e.getMessage()).containsIgnoringCase("proxy").doesNotContain("ppw").doesNotContain("pu:");
            }
        }
    }

    @Test
    void aNameOnlyTheProxyCanResolveIsAllowedButItsLocalDenialIsNot() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy(null)) {
            proxy.aliases.put("hg.invalid:80", new java.net.InetSocketAddress("127.0.0.1", fx.host.plainPort()));
            // proxy 없이는 풀 수 없는 이름이라 거절
            assertThatThrownBy(() -> pull(fx, "http://hg.invalid/", "")).isInstanceOf(HgAddressRejectedException.class);
            String rc = "[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\n";
            // 주소 글이 거절 대상(loopback)이면 proxy 가 있어도 거절하고 proxy 에 연결하지 않는다
            AddressPolicy none = AddressPolicy.defaults();
            try (Hg c = fx.client(rc, none)) {
                assertThatThrownBy(() -> c.pull().setSource(fx.plainUrl()).call()).isInstanceOf(HgAddressRejectedException.class);
            }
            assertThat(proxy.seen).isEmpty();
        }
    }

    @Test
    void anInvalidProxyHostIsAConfigError() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false)) {
            assertThatThrownBy(() -> pull(fx, fx.plainUrl(), "[http_proxy]\nhost = bad host:x\n")).isInstanceOf(HgException.class)
                    .satisfies(t -> assertThat(((HgException) t).kind()).isEqualTo(HgErrorKind.CONFIG));
        }
    }

    @Test
    void anApplicationCheckerStillSeesEveryNameSoAProxyOnlyNameIsRefused() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(false); TlsHost.Proxy proxy = new TlsHost.Proxy(null)) {
            proxy.aliases.put("hg.invalid:80", new java.net.InetSocketAddress("127.0.0.1", fx.host.plainPort()));
            AddressPolicy withChecker = AddressPolicy.builder().allow("127.0.0.1").checker(t -> true).build();
            try (Hg c = fx.client("[http_proxy]\nhost = 127.0.0.1:" + proxy.port() + "\n", withChecker)) {
                assertThatThrownBy(() -> c.pull().setSource("http://hg.invalid/").call()).isInstanceOf(HgAddressRejectedException.class);
            }
            assertThat(proxy.seen).isEmpty();
        }
    }

    @Test
    void jettyTlsConnectionWorksTheSameWay() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        try (TlsFx fx = TlsFx.open(true)) {
            assertThat(pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.caPem + "\n")).isEqualTo(5);
            assertThatThrownBy(() -> pull(fx, fx.tlsUrl(), "[web]\ncacerts = " + fx.otherCaPem + "\n"))
                    .satisfies(t -> assertRefused(t, "not trusted", fx));
        }
    }
}
