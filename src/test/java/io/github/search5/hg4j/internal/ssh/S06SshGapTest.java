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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.txn.RepoLock;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.RepoBundle;
import vectors.SafeFiles;
import vectors.Vectors;

/** S06 7 절 SSH 서버의 재감사(2차) ② 공백 메우기: T-54c(흐름 도중 서버 쪽 읽기 실패), T-69(느린 클라이언트와 잠금). */
class S06SshGapTest {
    private static final String Z = "0".repeat(40);

    private static Path copyOf(String name, Path work) throws Exception {
        RepoBundle repos = Vectors.bundle("S05", "repos.tar.xz");
        Path copy = repos.freshCopy(name);
        Path repo = work.resolve("r");
        Files.move(copy.resolve(name), repo);
        return repo;
    }

    private static String frame(String cmd, String... nameValue) {
        StringBuilder sb = new StringBuilder(cmd).append('\n');
        for (int i = 0; i < nameValue.length; i += 2) {
            sb.append(nameValue[i]).append(' ').append(nameValue[i + 1].length()).append('\n').append(nameValue[i + 1]);
        }
        return sb.toString();
    }

    // ---- S06 T-54c: 흐름 응답 도중 서버 쪽 읽기가 실패하면 세션을 끝내고 다음 명령을 읽지 않는다(오류 채널에 abort 줄)
    @Test
    void t54cAServerSideReadFailureMidStreamEndsTheSessionWithoutAnsweringTheNextCommand() throws Exception {
        Path work = SafeFiles.newTempDir("s06ssh-");
        try {
            Path repo = copyOf("W1-linear", work);
            try (Stream<Path> s = Files.walk(repo.resolve(".hg/store/data"))) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    Files.write(p, new byte[0]); // 파일 개정을 읽다가 실패하게 한다
                }
            }
            try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
                HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
                String in = frame("changegroup", "roots", Z) + frame("heads");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                server.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.ISO_8859_1)), out, err, false);
                String errText = err.toString(StandardCharsets.UTF_8);
                assertThat(errText).startsWith("abort: ").doesNotContain(work.toString()).doesNotContain("Exception");
                // 두 번째 명령 heads 의 답(40 자리 16진 node 와 줄바꿈)이 나가지 않았다: 틀이 어긋난 채 계속하지 않는다
                String sent = out.toString(StandardCharsets.ISO_8859_1);
                assertThat(sent).doesNotContain("bad81ee0f28c44af83e0a2de782d0e667afbcfd7\n");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    // ---- S03 C-24d: 서버를 연 뒤에 생긴 불러올 수 없는 필수 확장. hg 의 SSH 세션은 첫 명령 전에 abort 한다
    @Test
    void c24dARequiredExtensionAddedAfterOpenOverSsh() throws Exception {
        Path work = SafeFiles.newTempDir("s06ssh-");
        try {
            Path repo = copyOf("W1-linear", work);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
                HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
                Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nnosuchext =\nnosuchext:required = true\n",
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                Path marks = repo.resolve(".hg/bookmarks");
                String before = Files.exists(marks) ? Files.readString(marks) : null;
                for (String request : new String[] {frame("hello"), frame("capabilities"), frame("heads"),
                        frame("unbundle", "heads", "666f726365"), frame("pushkey", "namespace", "bookmarks", "key", "b",
                                "old", "", "new", "bad81ee0f28c44af83e0a2de782d0e667afbcfd7")}) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    ByteArrayOutputStream err = new ByteArrayOutputStream();
                    server.handle(new ByteArrayInputStream(request.getBytes(StandardCharsets.ISO_8859_1)), out, err, false);
                    assertThat(out.size()).as(request).isZero();
                    assertThat(err.toString(StandardCharsets.UTF_8)).as(request).isEqualTo("abort: request failed\n");
                }
                assertThat(Files.exists(marks) ? Files.readString(marks) : null).isEqualTo(before);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    // ---- S06 T-69: 느린 클라이언트가 읽기 요청으로 저장소 잠금을 붙들지 않는다
    @Test
    void t69ASlowReaderDoesNotHoldTheRepositoryLocks() throws Exception {
        Path work = SafeFiles.newTempDir("s06ssh-");
        try {
            Path repo = copyOf("W1-linear", work);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
                HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
                slowReaderLeavesLocksFree(server, repo, frame("heads"));
                slowReaderLeavesLocksFree(server, repo, frame("changegroup", "roots", Z));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void slowReaderLeavesLocksFree(HgSshServer server, Path repo, String in) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch blockedInWrite = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            OutputStream slow = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    blockedInWrite.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
            };
            Future<?> reader = pool.submit(() -> {
                server.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.ISO_8859_1)), slow, new ByteArrayOutputStream(), false);
                return null;
            });
            assertThat(blockedInWrite.await(30, TimeUnit.SECONDS)).as(in).isTrue();
            // 읽는 쪽이 쓰다 막혀 있는 동안 저장소 잠금과 작업 잠금을 곧바로 얻을 수 있다
            try (RepoLock store = RepoLock.acquire(repo.resolve(".hg/store/lock"), 0);
                    RepoLock wlock = RepoLock.acquire(repo.resolve(".hg/wlock"), 0)) {
                assertThat(store).isNotNull();
                assertThat(wlock).isNotNull();
            }
            release.countDown();
            reader.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    // ---- S06 7절: 오류 채널 쓰기가 실패해도 요청 처리는 계속한다
    @Test
    void anErrorChannelThatFailsOnWriteDoesNotStopTheSession() throws Exception {
        Path work = SafeFiles.newTempDir("s06ssh-");
        try {
            Path repo = copyOf("W1-linear", work);
            try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
                HgSshServer server = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
                // lookup 의 모르는 이름은 오류 채널에 글을 쓰게 하는 요청이다. 그 뒤의 heads 도 답해야 한다
                String in = frame("lookup", "key", "no-such-name-at-all") + frame("heads");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                OutputStream brokenErr = new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("error channel closed");
                    }
                };
                server.handle(new ByteArrayInputStream(in.getBytes(StandardCharsets.ISO_8859_1)), out, brokenErr, false);
                String sent = out.toString(StandardCharsets.ISO_8859_1);
                assertThat(sent).as("오류 채널이 막혀도 뒤 요청의 답이 나간다").contains("bad81ee0f28c44af83e0a2de782d0e667afbcfd7");
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
