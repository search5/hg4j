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

import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Input shapes of zstd bundles (reader-rule gap R3b1-31, V08): dictionary-id frames, skippable frames, multiple frames, extra bytes after a frame, a truncated checksum,
 * and an unknown Compression value. Each shape is checked against whether a real hg (the standard and the Rust implementation) accepts it with {@code unbundle}. Shapes that hg rejects or
 * crashes on must be rejected cleanly by this library; shapes that hg accepts must be accepted.
 */
class ZstdInputShapesTest {
    private static byte[] zstd(byte[] data, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("/usr/bin/zstd", "-q", "-c"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Thread t = new Thread(() -> {
            try (var o = p.getOutputStream()) {
                o.write(data);
            } catch (IOException ignored) {
                // the zstd process has exited
            }
        });
        t.start();
        byte[] out = p.getInputStream().readAllBytes();
        t.join();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return out;
    }

    private static byte[] bundle(String params, byte[]... frames) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.writeBytes("HG20".getBytes(StandardCharsets.ISO_8859_1));
        byte[] pr = params.getBytes(StandardCharsets.ISO_8859_1);
        b.writeBytes(new byte[] {0, 0, 0, (byte) pr.length});
        b.writeBytes(pr);
        for (byte[] f : frames) {
            b.writeBytes(f);
        }
        return b.toByteArray();
    }

    @Test
    void shapesAreAcceptedOrRejectedLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available() && java.nio.file.Files.isExecutable(Path.of("/usr/bin/zstd")));
        Path dir = SafeFiles.newTempDir("s04-zsshape");
        try {
            byte[] body = new byte[4];
            byte[] good = zstd(body);
            // dictionary: trained on many similar small files
            Path train = Files.createDirectory(dir.resolve("train"));
            List<String> tcmd = new ArrayList<>(List.of("/usr/bin/zstd", "-q", "--train", "-o", dir.resolve("d.dict").toString(),
                    "--maxdict=4096"));
            for (int i = 0; i < 200; i++) {
                Files.writeString(train.resolve("f" + i), ("bundle2 part " + i + " " + "abcdef".repeat(30)).repeat(3));
                tcmd.add(train.resolve("f" + i).toString());
            }
            assertThat(new ProcessBuilder(tcmd).redirectErrorStream(true).start().waitFor()).isZero();
            byte[] skip = {0x50, 0x2a, 0x4d, 0x18, 5, 0, 0, 0, 'a', 'b', 'c', 'd', 'e'};
            byte[] cut = java.util.Arrays.copyOf(good, good.length - 3);
            byte[] trailing = concat(good, "garbage-bytes".getBytes(StandardCharsets.ISO_8859_1));
            Map<String, byte[]> cases = new LinkedHashMap<>();
            cases.put("ok", bundle("Compression=ZS", good));
            cases.put("dict", bundle("Compression=ZS", zstd(body, "-D", dir.resolve("d.dict").toString())));
            cases.put("skip-before", bundle("Compression=ZS", skip, good));
            cases.put("skip-after", bundle("Compression=ZS", good, skip));
            cases.put("two-frames", bundle("Compression=ZS", zstd(new byte[2]), zstd(new byte[2])));
            cases.put("two-frames-after", bundle("Compression=ZS", good, good));
            cases.put("trailing", bundle("Compression=ZS", trailing));
            cases.put("trailing-zero", bundle("Compression=ZS", good, new byte[4]));
            cases.put("cut-checksum", bundle("Compression=ZS", cut));
            cases.put("unknown-comp", bundle("Compression=XX", good));
            cases.put("lower-comp", bundle("compression=ZS", good));
            List<String> bad = new ArrayList<>();
            String[] hgs = TestHg.rustAvailable() ? new String[] {"/usr/bin/hg", TestHg.RUST} : new String[] {"/usr/bin/hg"};
            for (Map.Entry<String, byte[]> e : cases.entrySet()) {
                Path f = dir.resolve(e.getKey() + ".hg");
                Files.write(f, e.getValue());
                String mine = BundleAcceptor.accept(new ByteArrayInputStream(e.getValue()), ExchangeLimits.defaults());
                boolean accepts = mine.equals("ok");
                for (String hg : hgs) {
                    Path repo = Files.createTempDirectory(dir, "r");
                    TestHg.runWith(hg, repo, "init", repo.toString());
                    TestHg.Out o = TestHg.runWith(hg, repo, "-R", repo.toString(), "unbundle", f.toString());
                    if ((o.rc() == 0) != accepts) {
                        bad.add(e.getKey() + ": " + hg + " rc=" + o.rc() + ", 우리 " + mine);
                    }
                }
                System.out.println("zstd 모양 " + e.getKey() + ": 우리 " + mine);
            }
            bad.forEach(System.out::println);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] o = new byte[a.length + b.length];
        System.arraycopy(a, 0, o, 0, a.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }
}
