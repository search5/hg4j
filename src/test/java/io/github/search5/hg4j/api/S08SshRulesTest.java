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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgAddressRejectedException;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgLimitException;
import io.github.search5.hg4j.errors.HgTransportException;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** SSH 원본의 구현 시험 항목: R-15, R-116(끝없는 배너), R-115(답 없는 원격의 마감), R-25(키 인증만), R-30(host 검사). */
class S08SshRulesTest {
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("s08ssh-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    private Hg open(boolean allowLoopback) throws Exception {
        return open(allowLoopback, null);
    }

    private Hg open(boolean allowLoopback, HgLimits limits) throws Exception {
        AddressPolicy.Builder ap = AddressPolicy.builder();
        if (allowLoopback) {
            ap.allow("127.0.0.1");
        }
        return Hg.open(work.resolve("dst"), OpenOptions.defaults().environment((limits == null ? HgEnvironment.builder().addressPolicy(ap.build()) : HgEnvironment.builder().addressPolicy(ap.build()).limits(limits)).build()));
    }

    private static Credentials key(RemoteFixtures.SshHg ssh) {
        return Credentials.sshKey("u", ssh.clientKeyFile, null, new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
    }

    @Test
    void anEndlessBannerStopsAtTheLimit() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            // 줄마다 따로 보내면 SSH 패킷이 줄 수(2만 7천 개)만큼 생겨 부하에서 마감을 넘겼다: 64 KiB 씩 보낸다
            byte[] block = "Welcome to the server, enjoy your stay\n".repeat(1680).getBytes(StandardCharsets.UTF_8);
            while (true) {
                out.write(block);
                out.flush();
            }
        }); Hg h = open(true, HgLimits.builder().readTimeout(Duration.ofSeconds(110)).build())) {
            // 답 앞 배너의 한도는 설정과 무관한 1 MiB 이다. 접속 확인 마감(readTimeout)에 먼저 걸리지 않게 넉넉히 둔다
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh))
                    .setTimeout(Duration.ofSeconds(100)).call())
                    .isInstanceOf(HgLimitException.class).hasMessageContaining("too much before its answer");
            // 시간 기준은 부하에 덜 민감하게 넉넉히 둔다(부하 평균 4 에서 45초가 걸린 적이 있다). 끝없이 기다리는 구현은
            // 위의 100초 마감(handshake 마감 R-16b 는 110초로 늘려 둠)이 HgCancelledException(TIMEOUT)으로 끊어 HgLimitException 단언에서 실패한다
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(120));
        }
    }

    /** 64바이트 줄(끝 줄바꿈 포함) {@code lines} 개의 배너 뒤에 hello 답을 낸다. */
    private Throwable pullAfterBanner(int lines) throws Exception {
        byte[] line = ("x".repeat(63) + "\n").getBytes(StandardCharsets.UTF_8);
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < lines; i++) {
                all.writeBytes(line);
            }
            all.writeBytes("21\ncapabilities: lookup\n1\n\n".getBytes(StandardCharsets.UTF_8));
            out.write(all.toByteArray());
            out.flush();
        }); Hg h = open(true)) {
            return org.assertj.core.api.Assertions.catchThrowable(() -> h.pull()
                    .setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh)).setTimeout(Duration.ofSeconds(100)).call());
        }
    }

    /** 답 앞 배너 잡음의 합은 1 MiB 까지 받고(경계 포함) 그것을 넘으면 {@code HgLimitException}. */
    @Test
    void bannerNoiseUpToOneMiBIsSkippedAndMoreIsALimitError() throws Exception {
        assertThatThrownBy(() -> {
            throw pullAfterBanner((1 << 20) / 64 + 1);
        }).isInstanceOf(HgLimitException.class).hasMessageContaining("too much before its answer");
        Throwable within = pullAfterBanner((1 << 20) / 64);
        // 잡음을 지나 hello 를 읽었으므로 한도 오류가 아니다(가짜 원격이 그 뒤를 답하지 않아 다른 전송 오류로 끝난다)
        assertThat(within).isInstanceOf(HgTransportException.class);
        assertThat(within.getMessage()).doesNotContain("too much before its answer").doesNotContain("no suitable response");
    }

    @Test
    void aSilentRemoteIsEndedByTheDeadline() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }); Hg h = open(true)) {
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key(ssh))
                    .setTimeout(Duration.ofSeconds(2)).call()).isInstanceOf(HgCancelledException.class)
                    .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
        }
    }

    @Test
    void withoutAKeyOrWithAWrongHostKeyNothingIsSent() throws Exception {
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> {
            throw new java.io.IOException("must not run");
        }); Hg h = open(true)) {
            // 키 없이(비밀번호는 SSH 에 넘기지 않는다)
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                    .setCredentials(Credentials.password("u", "pw".toCharArray())).call()).isInstanceOf(HgTransportException.class);
            // 틀린 서버 키 지문
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo")
                    .setCredentials(Credentials.sshKey("u", ssh.clientKeyFile, null,
                            new SshHostVerification.PinnedFingerprints(Set.of("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))))
                    .call()).isInstanceOf(HgTransportException.class);
        }
    }

    @Test
    void sshHostsAreCheckedLikeHttpHosts() throws Exception {
        try (Hg h = open(false)) {
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:2222/repo").call())
                    .isInstanceOf(HgAddressRejectedException.class);
            assertThatThrownBy(() -> h.pull().setSource("ssh://u@[::1]/repo").call()).isInstanceOf(HgAddressRejectedException.class);
        }
    }
}
