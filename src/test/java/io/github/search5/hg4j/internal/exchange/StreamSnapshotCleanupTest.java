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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Recovery;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 비정상 종료가 남긴 {@code store/hg4j-stream-*} 스냅샷 폴더는 다음 스냅샷을 만들 때와 recover 때 지운다. 쓰이는 중인
 * 스냅샷(표지 파일의 파일 잠금을 쥔 것)은 지우지 않는다.
 */
@SuppressWarnings("try") // 스냅샷은 닫을 때 지워지는 것이 목적이다
// S04 E-61c (1), (2)
class StreamSnapshotCleanupTest {
    private static List<String> snapshotDirs(Path store) throws Exception {
        try (Stream<Path> s = Files.list(store)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("hg4j-stream-")).sorted().toList();
        }
    }

    /** 죽은 프로세스가 남긴 모양: 표지 파일에 아무도 잠금을 쥐지 않은 폴더(하드 링크 파일 하나 포함). */
    private static void leaveStale(Path store, String name, boolean withMarker) throws Exception {
        Path dir = Files.createDirectory(store.resolve("hg4j-stream-" + name));
        Files.createLink(dir.resolve("0"), store.resolve("00changelog.i"));
        if (withMarker) {
            Files.createFile(dir.resolve(".alive"));
        }
    }

    /** 다른 프로세스에서 표지 파일의 잠금을 얻을 수 있는가(얻을 수 있으면 그 프로세스의 정리가 폴더를 지운다). */
    private static boolean anotherProcessCanLock(Path marker) throws Exception {
        Process p = new ProcessBuilder("python3", "-I", "-c",
                "import fcntl,sys\nf=open(sys.argv[1],'r+b')\ntry: fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept OSError: sys.exit(3)",
                marker.toString()).inheritIO().start();
        int rc = p.waitFor();
        assertThat(rc).isIn(0, 3);
        return rc == 0;
    }

    /** 같은 JVM 의 정리가 쓰이는 중인 표지를 열었다 닫아도 OS 잠금이 풀리지 않고 유지된다. */
    @Test
    void cleaningInTheSameProcessKeepsTheMarkerLockOfALiveSnapshot() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("streamlock");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            RepoLayout layout = OpenRepo.open(repo, HgEnvironment.builder().build()).layout();
            Path store = layout.storeDir();
            try (StreamClone.Snapshot live = StreamClone.snapshot(layout, false, 5000)) {
                Path marker = store.resolve(snapshotDirs(store).get(0)).resolve(".alive");
                assertThat(anotherProcessCanLock(marker)).as("처음").isFalse();
                StreamClone.removeStaleSnapshots(layout);
                assertThat(anotherProcessCanLock(marker)).as("같은 프로세스의 정리 뒤").isFalse();
            }
            assertThat(snapshotDirs(store)).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** 다른 JVM: 표준 입력이 닫힐 때까지 recover(저장소 잠금 아래의 정리)를 되풀이한다. */
    public static final class Cleaner {
        public static void main(String[] args) throws Exception {
            RepoLayout layout = OpenRepo.open(Path.of(args[0]), HgEnvironment.builder().build()).layout();
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            Thread watch = new Thread(() -> {
                try {
                    System.in.readAllBytes();
                } catch (java.io.IOException e) {
                    // 끝낸다
                }
                stop.set(true);
            });
            watch.setDaemon(true);
            watch.start();
            long end = System.nanoTime() + 60_000_000_000L;
            int rounds = 0;
            int overlapped = 0;
            while (!stop.get() && System.nanoTime() < end) {
                if (!snapshotDirs(layout.storeDir()).isEmpty()) {
                    overlapped++; // 상대의 스냅샷이 있는 동안 도는 정리
                }
                Recovery.recover(layout, 30_000);
                if (rounds++ == 0) {
                    System.out.println("ready");
                }
            }
            System.out.println("overlapped " + overlapped);
        }
    }

    @Test
    void anotherJvmCleaningWhileSnapshotsAreServedAndClosedBreaksNothing() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("streamtwo");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            RepoLayout layout = OpenRepo.open(repo, HgEnvironment.builder().build()).layout();
            ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                    System.getProperty("java.class.path"), Cleaner.class.getName(), repo.toString());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process other = pb.start();
            try {
                java.io.BufferedReader said = new java.io.BufferedReader(new java.io.InputStreamReader(other.getInputStream(),
                        java.nio.charset.StandardCharsets.UTF_8));
                assertThat(said.readLine()).isEqualTo("ready");
                for (int i = 0; i < 200; i++) {
                    try (StreamClone.Snapshot s = StreamClone.snapshot(layout, false, 30_000)) {
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        s.writeV1(out);
                        Thread.sleep(5); // 상대의 정리가 겹칠 틈
                        assertThat(out.size()).isGreaterThan(0);
                    }
                }
                assertThat(other.isAlive()).isTrue();
                other.getOutputStream().close();
                assertThat(other.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(other.exitValue()).isZero();
                String line = said.readLine();
                assertThat(line).startsWith("overlapped ");
                assertThat(Integer.parseInt(line.substring("overlapped ".length()))).as("정리가 실제로 겹친 횟수").isPositive();
            } finally {
                other.destroyForcibly();
            }
            assertThat(snapshotDirs(layout.storeDir())).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void staleSnapshotFoldersAreRemovedByTheNextSnapshotAndByRecoverButLiveOnesStay() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("streamclean");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            RepoLayout layout = OpenRepo.open(repo, HgEnvironment.builder().build()).layout();
            Path store = layout.storeDir();
            leaveStale(store, "dead0001", true);
            leaveStale(store, "dead0002", false); // 표지가 없는 옛 모양도 낡은 것으로 본다
            assertThat(snapshotDirs(store)).hasSize(2);
            try (StreamClone.Snapshot live = StreamClone.snapshot(layout, false, 5000)) {
                assertThat(snapshotDirs(store)).as("낡은 둘은 사라지고 지금 것만").hasSize(1);
                String liveName = snapshotDirs(store).get(0);
                leaveStale(store, "dead0003", true);
                try (StreamClone.Snapshot other = StreamClone.snapshot(layout, false, 5000)) {
                    assertThat(snapshotDirs(store)).as("쓰이는 중인 스냅샷은 지우지 않음").contains(liveName).hasSize(2)
                            .doesNotContain("hg4j-stream-dead0003");
                }
                leaveStale(store, "dead0004", true);
                assertThat(Recovery.recover(layout, 5000)).isEqualTo(Recovery.Outcome.NONE);
                assertThat(snapshotDirs(store)).containsExactly(liveName);
            }
            assertThat(snapshotDirs(store)).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** 다른 JVM: 스냅샷을 연 채 표준 출력에 알리고 기다린다(죽임을 당한다). */
    public static final class Holder {
        public static void main(String[] args) throws Exception {
            RepoLayout layout = OpenRepo.open(Path.of(args[0]), HgEnvironment.builder().build()).layout();
            try (StreamClone.Snapshot s = StreamClone.snapshot(layout, false, 30_000)) {
                System.out.println("ready");
                Thread.sleep(60_000);
            }
        }
    }

    /** 스냅샷을 쥔 프로세스가 {@code kill -9} 로 죽으면 남은 폴더를 다음 정리가 지우고, 살아 있는 동안은 지우지 않는다. */
    @Test
    void theFolderOfAKilledProcessIsRemovedByTheNextCleaning() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("streamkill");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            Files.writeString(repo.resolve("a"), "a\n");
            assertThat(TestHg.run(repo, "-R", repo.toString(), "ci", "-qAm", "a", "-d", "1 0").rc()).isZero();
            RepoLayout layout = OpenRepo.open(repo, HgEnvironment.builder().build()).layout();
            ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx64m",
                    "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp",
                    System.getProperty("java.class.path"), Holder.class.getName(), repo.toString());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            Process other = pb.start();
            try {
                assertThat(new java.io.BufferedReader(new java.io.InputStreamReader(other.getInputStream(),
                        java.nio.charset.StandardCharsets.UTF_8)).readLine()).isEqualTo("ready");
                StreamClone.removeStaleSnapshots(layout);
                assertThat(snapshotDirs(layout.storeDir())).as("살아 있는 동안").hasSize(1);
                other.destroyForcibly();
                assertThat(other.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(snapshotDirs(layout.storeDir())).as("죽은 직후").hasSize(1);
                assertThat(Recovery.recover(layout, 5000)).isEqualTo(Recovery.Outcome.NONE);
                assertThat(snapshotDirs(layout.storeDir())).isEmpty();
            } finally {
                other.destroyForcibly();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
