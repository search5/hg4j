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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Cancellation responsiveness when committing a large file whose content is shifted by one byte relative to its parent (so the
 * fingerprint read, same-offset delta and chunked delta paths all run). Measures the longest gap between two cancellation polls, and
 * the time taken to react to a cancellation raised partway through the commit; both must stay under 5 seconds. Tagged {@code heavy}.
 */
@Tag("heavy")
class CommitCancelGapHeavyTest {
    private static final int SIZE = 256 << 20;

    private static FileContent content(int prefix) {
        return () -> new InputStream() {
            private final Random random = new Random(1);
            private final byte[] block = new byte[1 << 16];
            private int inBlock = block.length;
            private int pos;
            private int head = prefix;

            @Override
            public int read() {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (head > 0) {
                    b[off] = '!';
                    head--;
                    return 1;
                }
                if (pos >= SIZE) {
                    return -1;
                }
                if (inBlock == block.length) {
                    random.nextBytes(block);
                    inBlock = 0;
                }
                int n = Math.min(Math.min(len, SIZE - pos), block.length - inBlock);
                System.arraycopy(block, inBlock, b, off, n);
                inBlock += n;
                pos += n;
                return n;
            }
        };
    }

    @Test
    void shiftedBigFile() throws Exception {
        Path work = SafeFiles.newTempDir("cgap");
        try {
            Path dir = work.resolve("r");
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Hg.init().setDirectory(dir).setOptions(options).call().close();
            HgUser user = new HgUser("t <t@x>");
            OffsetDateTime when = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);
            NodeId base;
            try (Hg hg = Hg.open(dir, options)) {
                base = hg.commit().setParent(new ParentSpec.Root()).setUser(user).setMessage("base").setDate(when)
                        .addChange(new FileChange.Put("big", content(0), null)).call().node();
            }
            AtomicInteger polls = new AtomicInteger();
            AtomicLong last = new AtomicLong();
            AtomicLong gap = new AtomicLong();
            long start = System.nanoTime();
            last.set(start);
            try (Hg hg = Hg.open(dir, options)) {
                hg.commit().setParent(new ParentSpec.Node(base)).setUser(user).setMessage("two").setDate(when)
                        .addChange(new FileChange.Put("big", content(1), null)).setProgressMonitor(() -> {
                            long now = System.nanoTime();
                            gap.accumulateAndGet(now - last.getAndSet(now), Math::max);
                            polls.incrementAndGet();
                            return false;
                        }).call();
            }
            long took = (System.nanoTime() - start) / 1_000_000;
            System.out.println("shifted commit " + took + " ms, polls " + polls + ", max gap " + gap.get() / 1_000_000 + " ms");
            assertThat(gap.get() / 1_000_000).isLessThan(5_000);
            for (int fraction = 1; fraction <= 3; fraction++) {
                int at = polls.get() * fraction / 4;
                AtomicInteger seen = new AtomicInteger();
                AtomicLong raised = new AtomicLong();
                try (Hg hg = Hg.open(dir, options)) {
                    var command = hg.commit().setParent(new ParentSpec.Node(base)).setUser(user).setMessage("three" + fraction).setDate(when)
                            .addChange(new FileChange.Put("big", content(2 + fraction), null)).setProgressMonitor(() -> {
                                if (seen.incrementAndGet() < at) {
                                    return false;
                                }
                                raised.compareAndSet(0, System.nanoTime());
                                return true;
                            });
                    assertThatThrownBy(command::call).isInstanceOf(HgCancelledException.class);
                }
                long answer = (System.nanoTime() - raised.get()) / 1_000_000;
                System.out.println("cancel at poll " + at + " answered in " + answer + " ms");
                assertThat(answer).isLessThan(5_000);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
