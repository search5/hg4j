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
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.transport.AddressPolicy;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** R3b2-08 의 끝없이 기다리게 되는 SSH 응답(S08 R-16b): 작업 마감 없이도 읽기 제한과 handshake 마감으로 끝난다. */
class SshStalledRemoteTest {
    private static final String CAPS = "capabilities: lookup known\n";
    private static final String CAPS_PROTO = "capabilities: lookup known protocaps\n";
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        RepoBundle repos = Vectors.bundle("S08", "repos.tar.xz");
        work = SafeFiles.newTempDir("sshstall-");
        S08VectorTest.copyTree(repos.master().resolve("empty"), work.resolve("dst"));
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    private static String frame(String s) {
        return s.length() + "\n" + s;
    }

    private static void emit(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void hang() {
        try {
            Thread.sleep(60_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void endsWithTimeout(RemoteFixtures.Backend backend) throws Exception {
        endsWithTimeout(0, backend);
    }

    private void endsWithTimeout(long window, RemoteFixtures.Backend backend) throws Exception {
        endsWithTimeout(window, HgLimits.builder().readTimeout(Duration.ofSeconds(3)).build(), backend);
    }

    private void endsWithTimeout(long window, HgLimits limits, RemoteFixtures.Backend backend) throws Exception {
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.1").build();
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, backend, window);
                Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults()
                        .environment(HgEnvironment.builder().addressPolicy(policy).limits(limits).build()))) {
            Credentials key = Credentials.sshKey("u", ssh.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(40), () -> {
                assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key).call())
                        .isInstanceOf(HgCancelledException.class)
                        .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.TIMEOUT));
            });
        }
    }

    @Test
    void aHelloLengthLongerThanWhatArrives() throws Exception {
        endsWithTimeout((cmd, in, out, err) -> {
            emit(out, "100000\n" + CAPS);
            hang();
        });
    }

    @Test
    void anOmittedBetweenAnswer() throws Exception {
        endsWithTimeout((cmd, in, out, err) -> {
            emit(out, frame(CAPS));
            hang();
        });
    }

    @Test
    void anOmittedProtocapsAnswer() throws Exception {
        endsWithTimeout((cmd, in, out, err) -> {
            emit(out, frame(CAPS_PROTO) + "1\n\n");
            hang();
        });
    }

    @Test
    void anOmittedAnswerToTheFirstCommand() throws Exception {
        endsWithTimeout((cmd, in, out, err) -> {
            emit(out, frame(CAPS) + "1\n\n");
            hang();
        });
    }

    /** 읽기마다의 제한보다 자주 한 바이트씩 보내는 원격: handshake 전체의 마감이 끝낸다. */
    @Test
    void aTrickledHandshake() throws Exception {
        endsWithTimeout((cmd, in, out, err) -> {
            while (true) {
                emit(out, "x");
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    /** 채널 창을 거의 열지 않고 요청을 읽지 않는 원격: handshake 의 쓰기가 막힌다. */
    @Test
    void aRemoteThatDoesNotReadTheHandshakeRequest() throws Exception {
        endsWithTimeout(16, (cmd, in, out, err) -> hang());
    }

    /** 요청을 다 읽기 전에 표준 오류를 쓰고 끝나는 원격(없는 원격 명령): 쓰기가 실패해도 원격의 글을 알린다. */
    @Test
    void aRemoteThatExitsBeforeReadingTheRequestKeepsItsDiagnostics() throws Exception {
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.1").build();
        RemoteFixtures.Backend backend = (cmd, in, out, err) -> {
            emit(err, "sh: nohg-here: not found\n");
            try {
                Thread.sleep(500); // 클라이언트의 쓰기가 창이 닫혀 막힌 뒤에 끝낸다
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, backend, 16);
                Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults()
                        .environment(HgEnvironment.builder().addressPolicy(policy).build()))) {
            Credentials key = Credentials.sshKey("u", ssh.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(40), () -> assertThatThrownBy(
                    () -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key).call())
                    .hasMessageContaining("nohg-here"));
        }
    }

    /** handshake 는 답하지만 그 뒤의 요청을 읽지 않는 원격: 명령 요청의 쓰기가 막힌다. */
    @Test
    void aRemoteThatStopsReadingAfterTheHandshake() throws Exception {
        endsWithTimeout(108, (cmd, in, out, err) -> {
            emit(out, frame(CAPS) + "1\n\n");
            hang();
        });
    }

    /** handshake 뒤에 읽기 제한보다 자주 한 바이트씩 답하는 원격: 명령에 마감이 없어도 원격 작업의 기본 마감이 끝낸다(S08 R-115a). */
    @Test
    void aTrickledAnswerAfterTheHandshakeEndsByTheDefaultRemoteTimeout() throws Exception {
        HgLimits limits = HgLimits.builder().readTimeout(Duration.ofSeconds(3)).remoteTimeout(Duration.ofSeconds(5)).build();
        endsWithTimeout(0, limits, (cmd, in, out, err) -> {
            emit(out, frame(CAPS) + "1\n\n");
            emit(out, "100000\n");
            while (true) {
                emit(out, "x");
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    @Test
    void theDefaultRemoteTimeoutIsADayAndMustBePositive() {
        assertThat(HgLimits.builder().build().remoteTimeout()).isEqualTo(Duration.ofHours(24));
        assertThat(HgLimits.builder().remoteTimeout(null).build().remoteTimeout()).isNull();
        assertThatThrownBy(() -> HgLimits.builder().remoteTimeout(Duration.ZERO).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 막힌 쓰기는 읽기 제한이 길어도 작업 마감이 깨우고, 연결을 닫는 데서 다시 기다리지 않는다(S08 R-16c, R-115a). */
    @Test
    void aBlockedWriteEndsByTheOperationTimeout() throws Exception {
        HgLimits limits = HgLimits.builder().readTimeout(Duration.ofSeconds(120)).remoteTimeout(Duration.ofSeconds(4)).build();
        endsWithTimeout(16, limits, (cmd, in, out, err) -> hang());
    }

    /** 막힌 쓰기 중의 취소는 읽기 제한을 기다리지 않고 끝낸다(12805). */
    @Test
    void aBlockedWriteEndsByCancellation() throws Exception {
        HgLimits limits = HgLimits.builder().readTimeout(Duration.ofSeconds(120)).build();
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.1").build();
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, (cmd, in, out, err) -> hang(), 16);
                Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults()
                        .environment(HgEnvironment.builder().addressPolicy(policy).limits(limits).build()))) {
            Credentials key = Credentials.sshKey("u", ssh.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            long start = System.nanoTime();
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(40), () -> {
                assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key)
                        .setProgressMonitor(() -> System.nanoTime() - start > 3_000_000_000L).call())
                        .isInstanceOf(HgCancelledException.class)
                        .satisfies(e -> assertThat(((HgCancelledException) e).kind()).isEqualTo(HgErrorKind.CANCELLED));
            });
        }
    }

    /** 32 KiB 를 넘는 요청을 느리지만 꾸준히 읽는 원격에는 읽기 제한이 쓰기 전체의 마감이 되지 않는다(12805). */
    @Test
    void aLargeRequestToASlowReaderIsNotTimedOut() throws Exception {
        java.util.concurrent.atomic.AtomicLong read = new java.util.concurrent.atomic.AtomicLong();
        RemoteFixtures.Backend backend = (cmd, in, out, err) -> {
            emit(out, frame(CAPS) + "1\n\n");
            byte[] buf = new byte[4096];
            while (read.get() < 100_000) {
                int n = in.read(buf);
                if (n < 0) {
                    return;
                }
                read.addAndGet(n);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
        };
        AddressPolicy policy = AddressPolicy.builder().allow("127.0.0.1").build();
        HgLimits limits = HgLimits.builder().readTimeout(Duration.ofSeconds(3)).build();
        try (RemoteFixtures.SshHg ssh = new RemoteFixtures.SshHg(work, backend, 4096);
                Hg h = Hg.open(work.resolve("dst"), OpenOptions.defaults()
                        .environment(HgEnvironment.builder().addressPolicy(policy).limits(limits).build()))) {
            Credentials key = Credentials.sshKey("u", ssh.clientKeyFile, null,
                    new SshHostVerification.PinnedFingerprints(Set.of(ssh.hostFingerprint)));
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
                assertThatThrownBy(() -> h.pull().setSource("ssh://u@127.0.0.1:" + ssh.port + "/repo").setCredentials(key)
                        .setRevisions(java.util.List.of("x".repeat(100_000))).call())
                        .isNotInstanceOf(HgCancelledException.class);
            });
        }
        assertThat(read.get()).isGreaterThanOrEqualTo(100_000);
    }
}
