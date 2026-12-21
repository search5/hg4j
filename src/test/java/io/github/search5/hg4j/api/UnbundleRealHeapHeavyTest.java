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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Unbundle under genuine heap exhaustion rather than injected exhaustion. Whatever heap size it is cut off at, the same process can
 * write again (after recover if needed), no lock or journal remains, and the repository passes real hg verify.
 */
@Tag("heavy")
class UnbundleRealHeapHeavyTest {
    @Test
    void theRepositoryStaysUsableAfterARealHeapExhaustion() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("urh-");
        try {
            assertThat(TestHg.run(work, "init", "src").rc()).isZero();
            Path src = work.resolve("src");
            Path many = Files.createDirectory(src.resolve("many"));
            for (int i = 0; i < 20_000; i++) {
                Files.writeString(many.resolve("a-file-with-a-long-name-" + i), "x" + i + "\n");
            }
            Files.write(src.resolve("big"), "0123456789abcde\n".repeat(1 << 20).getBytes(StandardCharsets.US_ASCII));
            assertThat(TestHg.run(src, "commit", "-A", "-q", "-m", "1", "-u", "t").rc()).isZero();
            assertThat(TestHg.run(src, "bundle", "--all", work.resolve("b.hg").toString()).rc()).isZero();
            List<String> seen = new ArrayList<>();
            boolean exhausted = false;
            for (String xmx : new String[] {"12m", "16m", "24m", "32m", "48m", "64m", "128m"}) {
                Path dst = work.resolve("d" + xmx);
                assertThat(TestHg.run(work, "init", dst.toString()).rc()).isZero();
                Path log = work.resolve(xmx + ".log");
                Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx" + xmx,
                        "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", System.getProperty("java.class.path"),
                        UnbundleRealHeapHeavyTest.class.getName(), dst.toString(), work.resolve("b.hg").toString())
                        .redirectErrorStream(true).redirectOutput(log.toFile()).start();
                boolean done = p.waitFor(4, TimeUnit.MINUTES);
                p.destroyForcibly();
                assertThat(done).isTrue();
                String out = Files.readString(log);
                assertThat(p.exitValue()).as(xmx + ": " + out).isZero();
                seen.add(xmx + " " + out.strip());
                assertThat(out).as(xmx).doesNotContain("OutOfMemoryError");
                exhausted |= !out.contains("applied");
                assertThat(TestHg.run(dst, "verify", "-q").rc()).as(xmx + " " + out).isZero();
                assertThat(dst.resolve(".hg/store/journal")).doesNotExist();
                assertThat(Files.exists(dst.resolve(".hg/store/lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
            }
            System.out.println(seen);
            assertThat(exhausted).as(seen.toString()).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Separate JVM: the arguments are the repository and the bundle. */
    public static void main(String[] args) throws Exception {
        String result = "applied";
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            try {
                hg.unbundle().setSource(Path.of(args[1])).call();
            } catch (HgException e) {
                result = "failed " + e.kind();
            } catch (OutOfMemoryError e) {
                result = "failed with OutOfMemoryError";
            }
        }
        // next write in the same process: a leftover journal is cleared by recover
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            if (Files.exists(Path.of(args[0], ".hg", "store", "journal"))) {
                hg.recover().call();
                result += " recovered";
            }
        }
        try (Hg hg = Hg.open(Path.of(args[0]))) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t <t@x>")).setMessage("after")
                    .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                    .addChange(new FileChange.Put("after", FileContent.of(new byte[] {'a'}), null)).call();
        }
        System.out.println(result);
        System.exit(0);
    }
}
