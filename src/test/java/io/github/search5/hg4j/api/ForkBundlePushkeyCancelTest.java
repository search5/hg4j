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

import io.github.search5.hg4j.errors.HgCancelledException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.wire.WireOptions;
import io.github.search5.hg4j.internal.wire.WireReplay;
import io.github.search5.hg4j.internal.wire.WireRequest;
import io.github.search5.hg4j.internal.wire.WireResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Cancelling fork, bundle or pushkey at any cancellation check ends in exactly one of two states: cancelled with no trace
 * left, or fully successful. No lock is left behind. The cancellation check starts returning true from the k-th call and
 * k is increased until every check position has been exercised.
 */
class ForkBundlePushkeyCancelTest {
    private static Path source(Path dir, boolean secret, boolean lfs) throws Exception {
        Path src = dir.resolve("src");
        assertThat(TestHg.run(dir, "init", src.toString()).rc()).isZero();
        if (lfs) {
            Files.writeString(src.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\nusercache = " + dir.resolve("uc") + "\n");
        }
        for (int i = 0; i < 3; i++) {
            Files.writeString(src.resolve("f" + i), "content " + i + "\n");
            assertThat(TestHg.run(src, "ci", "-qAm", "c" + i, "-d", i + " 0").rc()).isZero();
        }
        assertThat(TestHg.run(src, "bookmark", "-r", "0", "m").rc()).isZero();
        if (secret) {
            assertThat(TestHg.run(src, "phase", "-r", "2", "--secret", "--force").rc()).isZero();
        }
        return src;
    }

    private static void noLocks(Path repo) {
        assertThat(repo.resolve(".hg/wlock")).doesNotExist();
        assertThat(repo.resolve(".hg/store/lock")).doesNotExist();
    }

    private static void forkSweep(boolean secret, boolean lfs) throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("fcancel-");
        try {
            Path src = source(dir, secret, lfs);
            String expect = secret ? "1 0" : "2 1 0";
            for (int k = 0; k < 20_000; k++) {
                Path dest = dir.resolve("d" + k);
                AtomicInteger calls = new AtomicInteger();
                int from = k;
                try (Hg hg = Hg.open(src)) {
                    var result = hg.fork().setDestination(dest).setProgressMonitor(() -> calls.getAndIncrement() >= from).call();
                    assertThat(result.unfetchedObjects()).as("k=%d", k).isEmpty();
                    assertThat(TestHg.run(dest, "log", "-T", "{rev} ").out().trim()).as("k=%d", k).isEqualTo(expect);
                    var verify = TestHg.run(dest, "--config", "extensions.lfs=", "verify", "-q");
                    assertThat(verify.rc()).as("k=%d %s", k, verify.out()).isZero();
                    if (calls.get() <= k) {
                        return; // every check position has been passed
                    }
                } catch (HgCancelledException e) {
                    assertThat(dest).as("k=%d", k).doesNotExist();
                }
                noLocks(src);
            }
            throw new AssertionError("취소 확인 자리가 끝나지 않는다");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void forkByHardLink() throws Exception {
        forkSweep(false, false);
    }

    @Test
    void forkByPull() throws Exception {
        forkSweep(true, false);
    }

    @Test
    void forkWithObjects() throws Exception {
        forkSweep(false, true);
    }

    @Test
    void bundleToFile() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("bcancel-");
        try {
            Path src = source(dir, false, false);
            for (int k = 0; k < 20_000; k++) {
                Path out = dir.resolve("b" + k + ".hg");
                AtomicInteger calls = new AtomicInteger();
                int from = k;
                try (Hg hg = Hg.open(src)) {
                    hg.bundle().setOutput(out).setAll(true).setProgressMonitor(() -> calls.getAndIncrement() >= from).call();
                    assertThat(TestHg.run(dir, "debugbundle", out.toString()).rc()).as("k=%d", k).isZero();
                    if (calls.get() <= k) {
                        return;
                    }
                } catch (HgCancelledException e) {
                    assertThat(out).as("k=%d", k).doesNotExist();
                }
                noLocks(src);
            }
            throw new AssertionError("취소 확인 자리가 끝나지 않는다");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void pushkey() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("pcancel-");
        try {
            Path src = source(dir, false, false);
            Files.writeString(src.resolve(".hg/hgrc"), "[hooks]\nprepushkey = true\npretxnclose = true\n");
            String first = TestHg.run(src, "log", "-r", "0", "-T", "{node}").out();
            String last = TestHg.run(src, "log", "-r", "2", "-T", "{node}").out();
            for (int k = 0; k < 20_000; k++) {
                AtomicInteger calls = new AtomicInteger();
                int from = k;
                WireRequest q = WireRequest.of("pushkey", WireRequest.Transport.HTTP).arg("namespace", "bookmarks").arg("key", "m")
                        .arg("old", first).arg("new", last).cancelled(() -> calls.getAndIncrement() >= from);
                boolean ok;
                try (WireResponse resp = new io.github.search5.hg4j.internal.wire.WireServer(WireReplay.open(src), new WireOptions())
                        .execute(q)) {
                    ok = resp.kind() == WireResponse.Kind.TEXT && new String(resp.toBytes(), StandardCharsets.US_ASCII).startsWith("1");
                }
                String at = TestHg.run(src, "log", "-r", "m", "-T", "{node}").out();
                assertThat(at).as("k=%d ok=%s", k, ok).isEqualTo(ok ? last : first);
                noLocks(src);
                assertThat(src.resolve(".hg/store/journal")).doesNotExist();
                if (ok) {
                    if (calls.get() <= k) {
                        return;
                    }
                    assertThat(TestHg.run(src, "bookmark", "-f", "-r", "0", "m").rc()).isZero();
                }
            }
            throw new AssertionError("취소 확인 자리가 끝나지 않는다");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
