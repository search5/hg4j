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

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * The two lines {@code transaction abort!} and {@code rollback completed} (S02 C-4a) and the final state for a bundle2
 * {@code unbundle} the server receives. The same requests are sent to {@code serve --stdio} of real hg 7.2 and to this
 * server: a changegroup with no chunks, a changegroup the repository already has, and bundles cut at several positions.
 */
class UnbundleAbortLinesDifferentialTest {
    private static byte[] i32(int v) {
        return ByteBuffer.allocate(4).putInt(v).array();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            o.writeBytes(p);
        }
        return o.toByteArray();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] part(String type, byte[] params, byte[] payload) {
        byte[] h = cat(new byte[] {(byte) type.length()}, ascii(type), i32(7), params);
        return cat(i32(h.length), h, i32(payload.length), payload, i32(0));
    }

    private static final byte[] REPLYCAPS = part("replycaps", new byte[] {0, 0}, ascii("HG20\nchangegroup=01,02,03"));

    private static byte[] request(byte[] bundle) {
        return cat(ascii("unbundle\nheads 10\n666f726365"), ascii(bundle.length + "\n"), bundle, ascii("0\n"));
    }

    private static Path repo(Path work, String name, int revs) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
        for (int i = 0; i < revs; i++) {
            Files.writeString(repo.resolve("f" + i), "x" + i + "\n");
            assertThat(TestHg.run(repo, "ci", "-qAm", "c" + i, "-u", "t", "-d", i + " 0").rc()).isZero();
        }
        return repo;
    }

    private static String run(Path repo, byte[] input, boolean real) throws Exception {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        if (real) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", "ulimit -v 4000000; exec timeout 60 /usr/bin/hg -R \"$0\" serve --stdio",
                    repo.toString()).redirectErrorStream(true);
            pb.environment().put("HGRCPATH", "/dev/null");
            pb.environment().put("HGPLAIN", "1");
            Process p = pb.start();
            p.getOutputStream().write(input);
            p.getOutputStream().close();
            all.write(p.getInputStream().readAllBytes());
            p.waitFor(70, TimeUnit.SECONDS);
        } else {
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            try (Hg hg = Hg.open(repo)) {
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(input), all, err, false);
            } catch (Exception e) {
                all.writeBytes(ascii("[handle threw " + e.getClass().getSimpleName() + "]"));
            }
            err.writeTo(all);
        }
        String s = all.toString(StandardCharsets.ISO_8859_1);
        String revs = TestHg.run(repo, "log", "-T", "{rev}").out().strip();
        return "abort=" + s.contains("transaction abort!") + " rollback=" + s.contains("rollback completed") + " revs=" + revs;
    }

    @Test
    void emptyKnownAndTruncatedChangegroupsReportTheSameTransactionLines() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("abortlines");
        try {
            Path source = repo(work, "source", 3);
            Path file = work.resolve("all.hg");
            assertThat(TestHg.run(source, "bundle", "-q", "-a", "-t", "none-v2", file.toString()).rc()).isZero();
            byte[] bundle = Files.readAllBytes(file);
            // Insert {@code replycaps} after HG20 and a stream-parameter length of 0.
            assertThat(ByteBuffer.wrap(bundle, 4, 4).getInt()).isZero();
            byte[] full = cat(Arrays.copyOf(bundle, 8), REPLYCAPS, Arrays.copyOfRange(bundle, 8, bundle.length));
            byte[] params = cat(new byte[] {1, 0, 7, 2}, ascii("version02"));
            byte[] empty = cat(ascii("HG20"), i32(0), REPLYCAPS, part("CHANGEGROUP", params, new byte[12]), i32(0));
            Map<String, byte[]> scenes = new LinkedHashMap<>();
            Map<String, Integer> have = new LinkedHashMap<>();
            scenes.put("empty-changegroup", empty);
            have.put("empty-changegroup", 1);
            scenes.put("all-known", full);
            have.put("all-known", 3);
            for (int percent = 10; percent <= 90; percent += 5) {
                scenes.put("cut-" + percent, Arrays.copyOf(full, full.length * percent / 100));
                have.put("cut-" + percent, 0);
            }
            List<String> diffs = new ArrayList<>();
            for (var e : scenes.entrySet()) {
                int n = have.get(e.getKey());
                Path hgRepo = work.resolve(e.getKey() + "-hg");
                Path ours = work.resolve(e.getKey() + "-us");
                for (Path p : List.of(hgRepo, ours)) {
                    if (n == 0) {
                        repo(work, p.getFileName().toString(), 0);
                    } else {
                        assertThat(TestHg.run(work, "clone", "-q", "-U", "-r", Integer.toString(n - 1), source.toString(), p.toString()).rc())
                                .isZero();
                    }
                }
                String a = run(hgRepo, request(e.getValue()), true);
                String b = run(ours, request(e.getValue()), false);
                if (!a.equals(b)) {
                    diffs.add(e.getKey() + "\n  hg:   " + a + "\n  ours: " + b);
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
