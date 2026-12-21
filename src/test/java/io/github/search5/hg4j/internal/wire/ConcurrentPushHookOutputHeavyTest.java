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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Twenty pushes whose hooks each write almost 16 MiB complete within a 512 MiB heap even while all of their responses are held
 * at once (one hook-output copy per request; 320 MiB in total). Runs in a separate JVM.
 */
@Tag("heavy")
class ConcurrentPushHookOutputHeavyTest {
    private static final int PUSHES = 20;
    private static final int HOOK_BYTES = (16 << 20) - 4096;

    @Test
    void 동시_push_20개의_훅_출력() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("cph-");
        try {
            assertThat(TestHg.run(work, "init", "src").rc()).isZero();
            Files.writeString(work.resolve("src/f"), "x\n");
            assertThat(TestHg.run(work.resolve("src"), "commit", "-A", "-q", "-m", "1").rc()).isZero();
            assertThat(TestHg.run(work.resolve("src"), "bundle", "--all", "-t", "none-v1", work.resolve("b.hg").toString()).rc()).isZero();
            for (int i = 0; i < PUSHES; i++) {
                assertThat(TestHg.run(work, "init", "r" + i).rc()).isZero();
                Files.writeString(work.resolve("r" + i + "/.hg/hgrc"),
                        "[web]\nallow-push = *\npush_ssl = false\n[hooks]\nchangegroup.big = head -c " + HOOK_BYTES + " /dev/zero\n");
            }
            for (String transport : new String[] {"HTTP", "SSH"}) {
                Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
                        "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                        ConcurrentPushHookOutputHeavyTest.class.getName(), work.toString(), transport)
                        .redirectErrorStream(true).redirectOutput(work.resolve(transport + ".log").toFile()).start();
                boolean done = p.waitFor(5, TimeUnit.MINUTES);
                p.destroyForcibly();
                assertThat(done).isTrue();
                assertThat(p.exitValue()).as(Files.readString(work.resolve(transport + ".log"))).isZero();
                for (int i = 0; i < PUSHES; i++) {
                    assertThat(TestHg.run(work.resolve("r" + i), "strip", "--config", "extensions.strip=", "--no-backup", "-r", "0").rc())
                            .isZero();
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** A bundle1 push rejected by a hook also costs one hook-output copy per request. */
    @Test
    void 동시_bundle1_거절_push_20개의_훅_출력() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("cph1-");
        try {
            assertThat(TestHg.run(work, "init", "src").rc()).isZero();
            Files.writeString(work.resolve("src/f"), "x\n");
            assertThat(TestHg.run(work.resolve("src"), "commit", "-A", "-q", "-m", "1").rc()).isZero();
            assertThat(TestHg.run(work.resolve("src"), "bundle", "--all", "-t", "none-v1", work.resolve("b.hg").toString()).rc()).isZero();
            for (int i = 0; i < PUSHES; i++) {
                assertThat(TestHg.run(work, "init", "--config", "format.generaldelta=no", "--config", "format.sparse-revlog=no", "r" + i)
                        .rc()).isZero();
                Files.writeString(work.resolve("r" + i + "/.hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n[hooks]\npretxnchangegroup.big = head -c "
                        + HOOK_BYTES + " /dev/zero; exit 1\n");
            }
            for (String transport : new String[] {"HTTP", "SSH"}) {
                Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
                        "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                        ConcurrentPushHookOutputHeavyTest.class.getName(), work.toString(), transport, "bundle1")
                        .redirectErrorStream(true).redirectOutput(work.resolve(transport + ".log").toFile()).start();
                boolean done = p.waitFor(5, TimeUnit.MINUTES);
                p.destroyForcibly();
                assertThat(done).isTrue();
                assertThat(p.exitValue()).as(Files.readString(work.resolve(transport + ".log"))).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static final class Count extends OutputStream {
        long bytes;

        @Override
        public void write(int b) {
            bytes++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            bytes += len;
        }
    }

    /** Separate JVM entry point; arguments: work directory, transport kind, and optionally {@code bundle1}. */
    public static void main(String[] args) throws Exception {
        Path work = Path.of(args[0]);
        WireRequest.Transport transport = WireRequest.Transport.valueOf(args[1]);
        // A bundle2 made of a replycaps part and a version 01 changegroup part (an hg bundle file has no replycaps)
        byte[] v1 = Files.readAllBytes(work.resolve("b.hg")); // "HG10UN" + changegroup
        java.io.ByteArrayOutputStream two = new java.io.ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(two, Bundle2Writer.Compression.NONE)) {
            w.writePart("replycaps", List.of(), new byte[0]);
            w.writePart("CHANGEGROUP", List.of(PartParam.mandatory("version", "01")), java.util.Arrays.copyOfRange(v1, 6, v1.length));
            w.finish();
        }
        byte[] bundle = args.length > 2 ? v1 : two.toByteArray();
        CyclicBarrier held = new CyclicBarrier(PUSHES);
        var pool = Executors.newFixedThreadPool(PUSHES);
        List<Future<Long>> fs = new ArrayList<>();
        for (int i = 0; i < PUSHES; i++) {
            Path repo = work.resolve("r" + i);
            fs.add(pool.submit(() -> {
                WireServer server = new WireServer(WireReplay.open(repo), new WireOptions());
                WireRequest r = WireRequest.of("unbundle", transport).arg("heads", "666f726365".getBytes(StandardCharsets.US_ASCII));
                r.body(new ByteArrayInputStream(bundle));
                if (transport == WireRequest.Transport.SSH) {
                    r.errorChannel(true);
                }
                try (WireResponse resp = server.execute(r)) {
                    held.await(4, TimeUnit.MINUTES); // keeps every response alive at the same time
                    Count c = new Count();
                    resp.writeDiagnostic(c);
                    resp.writeTo(c);
                    if (c.bytes < HOOK_BYTES) {
                        java.io.ByteArrayOutputStream shortOne = new java.io.ByteArrayOutputStream();
                        resp.writeDiagnostic(shortOne);
                        resp.writeTo(shortOne);
                        throw new IOException("response is too short: " + shortOne.toString(StandardCharsets.ISO_8859_1));
                    }
                    return c.bytes;
                }
            }));
        }
        try {
            for (Future<Long> f : fs) {
                f.get(5, TimeUnit.MINUTES);
            }
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1); // when one fails, the others do not keep waiting
        }
        System.exit(0);
    }
}
