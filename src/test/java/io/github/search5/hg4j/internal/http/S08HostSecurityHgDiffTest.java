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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Gives the same {@code [hostsecurity]} and {@code [web] cacerts} settings to a real hg 7.2 and to this library's client and compares whether each succeeds or fails
 * (the server is a Tomcat with a certificate signed by a CA the test creates). Only the deliberate differences are allowed: even when the fingerprint matches,
 * the host name and validity period are still checked (hg skips the name check when the fingerprint matches), and a fingerprint list that contains only sha1 is rejected as a configuration error.
 */
@Tag("serial")
class S08HostSecurityHgDiffTest {
    private record Case(String name, Function<TlsFx, String> hgrc, boolean sameAsHg) {}

    private static boolean ours(TlsFx fx, String hgrc) {
        try (Hg c = fx.client(hgrc)) {
            c.pull().setSource(fx.tlsUrl()).call();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String hg(TlsFx fx, String hgrc, int n) throws Exception {
        Path dst = fx.dir.resolve("hgdst" + n);
        TestHg.Out init = TestHg.run(fx.dir, "init", dst.toString());
        assertThat(init.rc()).isZero();
        Files.writeString(dst.resolve(".hg/hgrc"), "\n" + hgrc + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        TestHg.Out o = TestHg.run(fx.dir, "pull", "-R", dst.toString(), fx.tlsUrl());
        return o.rc() == 0 ? "ok" : "fail: " + o.out().strip().lines().reduce((a, b) -> b).orElse("");
    }

    @Test
    void sameHostsecurityConfigGivesTheSameVerdictAsRealHg() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        List<String> report = new ArrayList<>();
        List<String> diffs = new ArrayList<>();
        try (TlsFx fx = TlsFx.open(false)) {
            String hex = fx.server.sha256();
            String otherSha = fx.otherCa.sha256();
            String sha1 = fx.server.sha1();
            String sha512 = fx.server.sha512();
            List<Case> cases = List.of(
                new Case("설정 없음(시스템 저장소)", f -> "", true),
                new Case("web.cacerts=CA", f -> "[web]\ncacerts = " + f.caPem + "\n", true),
                new Case("web.cacerts=다른 CA", f -> "[web]\ncacerts = " + f.otherCaPem + "\n", true),
                new Case("host:verifycertsfile=CA", f -> "[hostsecurity]\n127.0.0.1:verifycertsfile = " + f.caPem + "\n", true),
                new Case("host:verifycertsfile=다른 CA(web.cacerts=CA)", f -> "[web]\ncacerts = " + f.caPem
                        + "\n[hostsecurity]\n127.0.0.1:verifycertsfile = " + f.otherCaPem + "\n", true),
                new Case("지문 sha256 일치", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + hex + "\n", true),
                new Case("지문 sha256 콜론 대문자", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha256:"
                        + String.join(":", hex.split("(?<=\\G..)")).toUpperCase() + "\n", true),
                new Case("지문 sha256 불일치", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + otherSha + "\n", true),
                new Case("지문 불일치+verifycertsfile=CA", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + otherSha
                        + "\n127.0.0.1:verifycertsfile = " + f.caPem + "\n", true),
                new Case("지문 sha1 만(일치)", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha1:" + sha1 + "\n", false),
                new Case("지문 sha512 일치", f -> "[hostsecurity]\n127.0.0.1:fingerprints = sha512:" + sha512 + "\n", true),
                new Case("minimumprotocol=tls1.2(CA)", f -> "[web]\ncacerts = " + f.caPem + "\n[hostsecurity]\nminimumprotocol = tls1.2\n", true),
                new Case("minimumprotocol=tls1.3(CA)", f -> "[web]\ncacerts = " + f.caPem + "\n[hostsecurity]\nminimumprotocol = tls1.3\n", true),
                new Case("host:minimumprotocol=tls1.3(CA)", f -> "[web]\ncacerts = " + f.caPem
                        + "\n[hostsecurity]\n127.0.0.1:minimumprotocol = tls1.3\n", true),
                new Case("minimumprotocol=tls9(CA)", f -> "[web]\ncacerts = " + f.caPem + "\n[hostsecurity]\nminimumprotocol = tls9\n", true),
                new Case("다른 host 의 verifycertsfile", f -> "[hostsecurity]\nexample.org:verifycertsfile = " + f.caPem + "\n", true));
            int n = 0;
            for (Case c : cases) {
                String rc = c.hgrc().apply(fx);
                boolean us = ours(fx, rc);
                String them = hg(fx, rc, n++);
                String line = c.name() + " | hg=" + them + " | 우리=" + (us ? "ok" : "fail");
                report.add(line);
                if (us != them.equals("ok") && c.sameAsHg()) {
                    diffs.add(line);
                }
            }
        }
        report.forEach(l -> System.out.println("HOSTSEC " + l));
        assertThat(diffs).as("의도하지 않은 차이").isEmpty();
    }

    @Test
    void certificateNameAndExpiryDifferencesFromHgAreTheDocumentedOnes() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        List<String> report = new ArrayList<>();
        try (TlsFx fx = TlsFx.open(false, List.of("DNS:other.example"), null, TlsFx.RC_PUSH_SSL, false)) {
            String ca = "[web]\ncacerts = " + fx.caPem + "\n";
            String pin = "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + fx.server.sha256() + "\n";
            report.add("이름 불일치+CA | hg=" + hg(fx, ca, 100) + " | 우리=" + (ours(fx, ca) ? "ok" : "fail"));
            report.add("이름 불일치+지문 | hg=" + hg(fx, pin, 101) + " | 우리=" + (ours(fx, pin) ? "ok" : "fail"));
            assertThat(ours(fx, ca)).isFalse();
            assertThat(ours(fx, pin)).isFalse(); // deliberate difference: the name is checked even when the fingerprint matches
        }
        try (TlsFx fx = TlsFx.open(false, TlsFx.DEFAULT_SANS, null, TlsFx.RC_PUSH_SSL, true)) {
            String ca = "[web]\ncacerts = " + fx.caPem + "\n";
            String pin = "[hostsecurity]\n127.0.0.1:fingerprints = sha256:" + fx.server.sha256() + "\n";
            report.add("만료+CA | hg=" + hg(fx, ca, 102) + " | 우리=" + (ours(fx, ca) ? "ok" : "fail"));
            report.add("만료+지문 | hg=" + hg(fx, pin, 103) + " | 우리=" + (ours(fx, pin) ? "ok" : "fail"));
            assertThat(ours(fx, ca)).isFalse();
            assertThat(ours(fx, pin)).isFalse(); // deliberate difference: the validity period is checked even when the fingerprint matches (hg accepts it)
        }
        report.forEach(l -> System.out.println("HOSTSEC " + l));
    }
}
