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
package io.github.search5.hg4j.internal.push;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 받기 임시 파일을 다 쓰지 못하는 경우. 몸통을 읽다가 끊기거나 파일 시스템이 더 받지 않으면(디스크 가득의 대역으로
 * 프로세스의 파일 크기 한도 {@code ulimit -f}) 입출력 오류로 끝나고, 일부만 써진 임시 파일이 남지 않으며 저장소는 그대로이고, 다음 push 는
 * 받는다. 임시 파일 이름은 {@code Files.createTempFile} 이 새 파일로만 만들어 겹칠 수 없고, 같은 이름꼴의 남은 것은
 * {@code UnbundleBodyShapeTest.staleSpoolCleanupNeverFollowsLinksOrRemovesFolders} 가 본다.
 */
class PushSpoolFailureTest {
    /** 다른 JVM: {@code 저장소 몸통파일}. 결과 한 줄을 낸다. */
    public static final class Receive {
        public static void main(String[] args) throws Exception {
            OpenRepo open = OpenRepo.open(Path.of(args[0]), HgEnvironment.builder().build());
            try (InputStream in = Files.newInputStream(Path.of(args[1]))) {
                PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(in));
                System.out.println("answered rejected=" + r.rejected());
            } catch (IOException e) {
                System.out.println("io-error " + e.getMessage());
            }
        }
    }

    private static List<String> spools(Path repo) throws IOException {
        try (var s = Files.list(repo.resolve(".hg"))) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("push-recv-")).toList();
        }
    }

    private static byte[] bundle(Path dir) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        byte[] noise = new byte[1 << 20];
        new Random(3).nextBytes(noise);
        Files.write(src.resolve("x"), noise);
        assertThat(TestHg.run(src, "-R", src.toString(), "ci", "-qAm", "x", "-d", "2 0").rc()).isZero();
        Path b = dir.resolve("b.hg");
        assertThat(TestHg.run(src, "-R", src.toString(), "bundle", "-q", "-a", "-t", "none-v1", b.toString()).rc()).isZero();
        return Files.readAllBytes(b);
    }

    private static Path empty(Path dir) throws Exception {
        Path dest = dir.resolve("dest");
        assertThat(TestHg.run(dir, "init", dest.toString()).rc()).isZero();
        return dest;
    }

    private static String revs(Path repo) throws Exception {
        return TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{rev} ").out().trim();
    }

    private static boolean push(Path repo, byte[] body) throws IOException {
        OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
        return !new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(new ByteArrayInputStream(body))).rejected();
    }

    @Test
    void aBodyThatFailsHalfwayLeavesNoPartialSpool() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("spoolcut-");
        try {
            byte[] body = bundle(dir);
            Path dest = empty(dir);
            InputStream broken = new SequenceInputStream(new ByteArrayInputStream(body, 0, body.length / 2), new InputStream() {
                @Override
                public int read() throws IOException {
                    assertThat(spools(dest).stream().filter(n -> n.endsWith(".tmp")).toList()).as("실패 시점에는 받는 중인 파일이 있다").hasSize(1);
                    throw new IOException("connection reset");
                }
            });
            OpenRepo open = OpenRepo.open(dest, HgEnvironment.builder().build());
            org.assertj.core.api.Assertions
                    .assertThatThrownBy(() -> new PushReceiver(open, new PushPolicy()).unbundle(new UnbundleRequest(broken)))
                    .isInstanceOf(IOException.class).hasMessageContaining("connection reset");
            assertThat(spools(dest)).isEmpty();
            assertThat(revs(dest)).isEmpty();
            assertThat(push(dest, body)).isTrue();
            assertThat(revs(dest)).isEqualTo("0");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void aFullFileSystemWhileSpoolingLeavesNoPartialSpool() throws Exception {
        Assumptions.assumeTrue(TestHg.available() && Files.isExecutable(Path.of("/bin/bash")));
        Path dir = SafeFiles.newTempDir("spoolfull-");
        try {
            byte[] body = bundle(dir);
            Path file = Files.write(dir.resolve("body"), body);
            Path dest = empty(dir);
            // 파일 하나가 64 KiB 를 넘으면 쓰기가 실패한다
            Process p = new ProcessBuilder("/bin/bash", "-c", "ulimit -f 64; exec \"$@\"", "x",
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx128m", "-XX:-UsePerfData",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                    Receive.class.getName(), dest.toString(), file.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(out).isZero();
            assertThat(out).startsWith("io-error ");
            assertThat(spools(dest)).isEmpty();
            assertThat(revs(dest)).isEmpty();
            assertThat(push(dest, body)).isTrue();
            assertThat(revs(dest)).isEqualTo("0");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
