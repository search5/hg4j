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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.CommitCommand;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** 분리형이 되는 filelog 를 많이 쓰는 트랜잭션이 파일마다 남기는 힙을 잰다. */
@Tag("heavy")
class SplitFilelogHeapMeasureTest {
    private static long used() {
        System.gc();
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private static long retained(int files) throws Exception {
        Path work = SafeFiles.newTempDir("splitheap");
        try {
            Path dir = work.resolve("r");
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            Hg.init().setDirectory(dir).setOptions(options).call().close();
            AtomicLong peak = new AtomicLong();
            long before = used();
            try (Hg hg = Hg.open(dir, options)) {
                CommitCommand c = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("m")
                        .setDate(OffsetDateTime.of(2023, 11, 14, 0, 0, 0, 0, ZoneOffset.UTC));
                for (int i = 0; i < files; i++) {
                    int seed = i;
                    c.addChange(new FileChange.Put("f" + i, (FileContent) () -> {
                        byte[] data = new byte[140 << 10];
                        new Random(seed).nextBytes(data);
                        return new java.io.ByteArrayInputStream(data);
                    }, null));
                }
                // changeset 을 쓴 뒤(모든 파일을 쓴 뒤, 닫기 전)의 힙
                c.setHooks(io.github.search5.hg4j.hooks.HgHooks.builder().onPreCommitChangeset(ctx -> {
                    peak.set(used());
                    return true;
                }).build());
                c.call();
            }
            return peak.get() - before;
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void heapPerSplitFile() throws Exception {
        long small = retained(900);
        long big = retained(2400);
        long perFile = (big - small) / 1500;
        System.out.println("split filelog heap: 900 files " + small / 1024 + ", 2400 files " + big / 1024 + " KiB, per file " + perFile + " B");
        assertThat(perFile).isLessThan(8 << 10);
    }
}
