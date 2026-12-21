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
import io.github.search5.hg4j.internal.txn.Recovery;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * In concurrent pushes, one request's cleanup of leftover receive temp files (R-101a) must neither delete nor lock a temp file another request has just created.
 * The body is not a bundle, so the result is always a rejection {@code 0}, and no request may end with an exception.
 */
class ConcurrentSpoolCleanupTest {
    @Test
    void aReceivingRequestSurvivesTheCleanupOfOtherRequests(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available());
        assertThat(TestHg.run(dir, "init", "r").rc()).isZero();
        Path repo = dir.resolve("r");
        Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        AtomicBoolean done = new AtomicBoolean();
        List<Thread> pushers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            pushers.add(new Thread(() -> {
                try {
                    OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
                    for (int i = 0; i < 400 && failures.isEmpty(); i++) {
                        PushResponse r = new PushReceiver(open, new PushPolicy()).unbundle(
                                new UnbundleRequest(new ByteArrayInputStream("not a bundle".getBytes(StandardCharsets.US_ASCII))));
                        assertThat(new String(r.bodyBytes(), StandardCharsets.US_ASCII)).isEqualTo("0\n");
                    }
                } catch (Throwable e) {
                    failures.add(e);
                }
            }));
        }
        Thread cleaner = new Thread(() -> {
            try {
                OpenRepo open = OpenRepo.open(repo, HgEnvironment.builder().build());
                while (!done.get()) {
                    Recovery.removeStalePushSpools(open.layout());
                }
            } catch (Throwable e) {
                failures.add(e);
            }
        });
        pushers.forEach(Thread::start);
        cleaner.start();
        for (Thread t : pushers) {
            t.join();
        }
        done.set(true);
        cleaner.join();
        assertThat(failures).isEmpty();
        try (var left = Files.newDirectoryStream(repo.resolve(".hg"), Recovery.PUSH_SPOOL_PREFIX + "*")) {
            assertThat(left).isEmpty();
        }
    }

    /** A temp file left by a dead process (locked by nobody) is still deleted. */
    @Test
    void anAbandonedSpoolIsStillRemoved(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available());
        assertThat(TestHg.run(dir, "init", "r").rc()).isZero();
        Path left = Files.createFile(dir.resolve("r/.hg/" + Recovery.PUSH_SPOOL_PREFIX + "dead.tmp"));
        Recovery.removeStalePushSpools(OpenRepo.open(dir.resolve("r"), HgEnvironment.builder().build()).layout());
        assertThat(left).doesNotExist();
    }
}
