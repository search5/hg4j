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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V22(S14 M-8): 커밋과 태그는 큰 파일의 해시, 압축, 저장과 큰 {@code .hgtags} 읽기 도중에도 취소 요청 뒤 5초 안에 응한다. 취소되면 저장소
 * 불변, 잠금 해제, 남는 파일 없음. 지연을 바꿔 가며 같은 입력을 취소해 단계별(입력을 모으는 중, 해시, 압축과 쓰기) 응답을 본다.
 */
@Tag("heavy")
class V22CancelHeavyTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
    private static final long LIMIT_MILLIS = 5000;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    /** 압축이 되지 않는 의사 난수 바이트를 {@code size} 만큼 흘리는 입력. */
    private static FileContent random(long size) {
        return () -> new InputStream() {
            private long left = size;
            private long x = 0x9E3779B97F4A7C15L;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (left <= 0) {
                    return -1;
                }
                int n = (int) Math.min(len, left);
                for (int i = 0; i < n; i++) {
                    x ^= x << 13;
                    x ^= x >>> 7;
                    x ^= x << 17;
                    b[off + i] = (byte) (x >>> 24);
                }
                left -= n;
                return n;
            }
        };
    }

    private static void assertUntouched(Path dir) throws IOException {
        assertThat(Files.exists(dir.resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(Files.exists(dir.resolve(".hg/store/journal"))).isFalse();
        try (Stream<Path> s = Files.list(dir.resolve(".hg"))) {
            assertThat(s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("scratch-")).toList()).isEmpty();
        }
    }

    /** 취소 신호를 {@code delayMillis} 뒤에 올리고, 신호를 올린 시각부터 호출이 끝난 시각까지의 밀리초를 돌려준다(끝까지 성공했으면 -1). */
    private static long runCancelled(Hg hg, java.util.concurrent.Callable<?> call, long delayMillis, AtomicBoolean flag) throws Exception {
        AtomicLong raisedAt = new AtomicLong();
        Thread timer = new Thread(() -> {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                return;
            }
            raisedAt.set(System.nanoTime());
            flag.set(true);
        });
        timer.start();
        try {
            call.call();
            timer.interrupt();
            return -1;
        } catch (HgCancelledException e) {
            long end = System.nanoTime();
            assertThat(raisedAt.get()).as("취소 신호가 오르기 전에 끝났다").isNotZero();
            return (end - raisedAt.get()) / 1_000_000;
        } finally {
            timer.join();
        }
    }

    @Test
    void 큰_파일_커밋은_단계마다_취소에_5초_안에_응한다() throws Exception {
        Path work = SafeFiles.newTempDir("v22cx");
        try {
            int cancelled = 0;
            for (long delay : new long[] {300, 2500, 6000, 12000}) {
                Path dir = work.resolve("r" + delay);
                Hg.init().setDirectory(dir).setOptions(options()).call().close();
                try (Hg hg = Hg.open(dir, options())) {
                    AtomicBoolean flag = new AtomicBoolean();
                    long took = runCancelled(hg, () -> hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("big")
                            .setDate(WHEN).setProgressMonitor(flag::get).addChange(new FileChange.Put("big", random(900L << 20), null)).call(),
                            delay, flag);
                    if (took >= 0) {
                        cancelled++;
                        assertThat(took).as("delay " + delay + "ms 에서 취소 응답").isLessThan(LIMIT_MILLIS);
                        assertThat(hg.verify().call().changesets()).isZero();
                        assertUntouched(dir);
                    }
                }
            }
            assertThat(cancelled).as("적어도 두 지연에서는 실제로 취소되어야 한다").isGreaterThanOrEqualTo(2);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 큰_hgtags_를_읽고_쓰는_태그_만들기도_취소에_응한다() throws Exception {
        Path work = SafeFiles.newTempDir("v22cx");
        try {
            Path dir = work.resolve("r");
            Hg.init().setDirectory(dir).setOptions(options()).call().close();
            String base;
            try (Hg hg = Hg.open(dir, options())) {
                var first = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("a").setDate(WHEN)
                        .addChange(new FileChange.Put("a", FileContent.of("a".getBytes(StandardCharsets.UTF_8)), null)).call();
                base = first.node().toHex();
                String line = base + " alpha\n";
                long total = 400L << 20;
                FileContent big = () -> new InputStream() {
                    private long pos;

                    @Override
                    public int read() {
                        byte[] one = new byte[1];
                        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) {
                        if (pos >= total) {
                            return -1;
                        }
                        int n = (int) Math.min(len, total - pos);
                        for (int i = 0; i < n; i++) {
                            b[off + i] = (byte) line.charAt((int) ((pos + i) % line.length()));
                        }
                        pos += n;
                        return n;
                    }
                };
                hg.commit().setParent(new ParentSpec.Node(first.node())).setUser(USER).setMessage("tags").setDate(WHEN)
                        .addChange(new FileChange.Put(".hgtags", big, null)).call();
            }
            int cancelled = 0;
            try (Hg hg = Hg.open(dir, options())) {
                io.github.search5.hg4j.NodeId head = hg.tags().call().stream().filter(t -> t.name().equals("tip")).findFirst().orElseThrow().node();
                long before = Files.size(dir.resolve(".hg/store/00changelog.i"));
                for (long delay : new long[] {300, 1500, 4000}) {
                    AtomicBoolean flag = new AtomicBoolean();
                    long took = runCancelled(hg, () -> hg.tag().setParent(new ParentSpec.Node(head)).setNames(List.of("beta"))
                            .setTarget(io.github.search5.hg4j.NodeId.fromHex(base)).setUser(USER).setDate(WHEN)
                            .setProgressMonitor(flag::get).call(), delay, flag);
                    if (took >= 0) {
                        cancelled++;
                        assertThat(took).as("delay " + delay + "ms 에서 취소 응답").isLessThan(LIMIT_MILLIS);
                        assertThat(Files.size(dir.resolve(".hg/store/00changelog.i"))).isEqualTo(before);
                        assertUntouched(dir);
                    }
                }
            }
            assertThat(cancelled).isGreaterThanOrEqualTo(1);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @SuppressWarnings("unused")
    private static void unused(OutputStream o) {}
}
