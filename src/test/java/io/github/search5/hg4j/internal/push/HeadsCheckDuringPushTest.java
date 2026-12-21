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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * While one push is being applied (including a changelog converting from inline to separate data), another request's lock-free heads check reads either the earlier or the later state
 * without an exception. An exception would become HTTP 500.
 */
@Tag("slow")
class HeadsCheckDuringPushTest {
    private static final int STEPS = 30;

    private static void hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    @Test
    void readersSeeNoFailureWhilePushesApply(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available());
        hg(dir, "init", "src");
        hg(dir, "init", "dst");
        Path src = dir.resolve("src");
        Random random = new Random(493);
        List<byte[]> bundles = new ArrayList<>();
        for (int i = 0; i < STEPS; i++) {
            Files.writeString(src.resolve("f" + i), "x" + i);
            StringBuilder message = new StringBuilder();
            for (int j = 0; j < 12_000; j++) {
                message.append((char) ('a' + random.nextInt(26))).append(j % 60 == 59 ? "\n" : "");
            }
            Files.writeString(dir.resolve("message"), message);
            hg(src, "commit", "-A", "-q", "-l", dir.resolve("message").toString(), "-d", "0 0");
            Path bundle = dir.resolve("b" + i);
            hg(src, "bundle", "-q", "-t", "v1", "--base", i == 0 ? "null" : Integer.toString(i - 1), "-r", Integer.toString(i), bundle.toString());
            bundles.add(Files.readAllBytes(bundle));
        }
        Path dst = dir.resolve("dst");
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger reads = new AtomicInteger();
        String hashed = "686173686564 " + "0".repeat(40);
        List<Thread> readers = new ArrayList<>();
        for (int t = 0; t < 2; t++) {
            readers.add(new Thread(() -> {
                while (!done.get() && failures.isEmpty()) {
                    try {
                        OpenRepo open = OpenRepo.open(dst, HgEnvironment.builder().build());
                        HeadsCheck.matches(open, hashed);
                        reads.incrementAndGet();
                    } catch (Throwable e) {
                        failures.add(e);
                    }
                }
            }));
        }
        readers.forEach(Thread::start);
        try {
            for (byte[] bundle : bundles) {
                OpenRepo open = OpenRepo.open(dst, HgEnvironment.builder().build());
                PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(
                        new UnbundleRequest(new java.io.ByteArrayInputStream(bundle)).headsArg("666f726365"));
                assertThat(r.rejected()).as(new String(r.bodyBytes(), StandardCharsets.ISO_8859_1)).isFalse();
            }
        } finally {
            done.set(true);
            for (Thread t : readers) {
                t.join();
            }
        }
        assertThat(failures).isEmpty();
        assertThat(reads.get()).isPositive();
        assertThat(Files.exists(dst.resolve(".hg/store/00changelog.d"))).as("분리형으로 바뀌는 구간을 지났다").isTrue();
        hg(dst, "verify", "-q");
    }
}
