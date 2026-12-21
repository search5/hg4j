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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.exchange.BundleException;
import io.github.search5.hg4j.internal.exchange.BundleReader;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.Part;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S04 E-17a, E-73, 8.1: the output when bundle creation fails, the default bundlespec, and bundlespec values that are not booleans. */
class BundleOutputFailureTest {
    private static void commitOne(Hg h) throws Exception {
        h.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("a")).setMessage("m")
                .addChange(new FileChange.Put("f", FileContent.of("x\n".getBytes(StandardCharsets.US_ASCII)), null)).call();
    }

    private static void breakFilelog(Path repo) throws Exception {
        Files.delete(repo.resolve(".hg/store/data/f.i"));
    }

    @Test
    void aFailedBundleKeepsTheExistingDestinationFile() throws Exception {
        Path root = SafeFiles.newTempDir("bof");
        try {
            Path repo = root.resolve("r");
            try (Hg h = Hg.init().setDirectory(repo).call()) {
                commitOne(h);
            }
            breakFilelog(repo);
            Path out = root.resolve("o.hg");
            byte[] old = "previous bundle".getBytes(StandardCharsets.US_ASCII);
            Files.write(out, old);
            try (Hg h = Hg.open(repo)) {
                assertThatThrownBy(() -> h.bundle().setOutput(out).setAll(true).call()).isInstanceOf(Exception.class);
            }
            assertThat(out).hasBinaryContent(old);
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void aFailedBundleToASinkDoesNotEndTheChangegroupPartNormally() throws Exception {
        Path root = SafeFiles.newTempDir("bof");
        try {
            Path repo = root.resolve("r");
            try (Hg h = Hg.init().setDirectory(repo).call()) {
                commitOne(h);
            }
            breakFilelog(repo);
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            try (Hg h = Hg.open(repo)) {
                assertThatThrownBy(() -> h.bundle().setSink(sink).setSpec(BundleSpec.parse("none-v2")).setAll(true).call())
                        .isInstanceOf(Exception.class);
            }
            try (BundleReader r = BundleReader.open(new ByteArrayInputStream(sink.toByteArray()), ExchangeLimits.defaults())) {
                Part p = r.nextPart();
                if (p != null) { // if the part header was already written, the payload must come out truncated
                    assertThatThrownBy(() -> p.payload().transferTo(ByteArrayOutputStream.nullOutputStream()))
                            .isInstanceOf(BundleException.class);
                }
            } catch (BundleException truncatedBeforeThePart) {
                assertThat(truncatedBeforeThePart.reason()).isEqualTo(BundleException.Reason.TRUNCATED);
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    /** Observed on hg 7.2: {@code hg bundle -a} on a repository without generaldelta produces {@code HG10BZ}. */
    @Test
    void theDefaultSpecOfARepositoryWithoutGeneraldeltaIsBundle1() throws Exception {
        Path root = SafeFiles.newTempDir("bof");
        try {
            Path repo = root.resolve("r");
            Hg.init().setDirectory(repo).call().close();
            for (String f : new String[] {".hg/requires", ".hg/store/requires"}) {
                Path p = repo.resolve(f);
                if (Files.exists(p)) {
                    Files.write(p, Files.readAllLines(p).stream()
                            .filter(l -> !l.equals("generaldelta") && !l.equals("sparserevlog")).toList());
                }
            }
            Path out = root.resolve("o.hg");
            try (Hg h = Hg.open(repo)) {
                commitOne(h);
                h.bundle().setOutput(out).setAll(true).call();
            }
            assertThat(new String(Files.readAllBytes(out), 0, 6, StandardCharsets.US_ASCII)).isEqualTo("HG10BZ");
        } finally {
            SafeFiles.deleteTree(root);
        }
    }

    @Test
    void anObsolescenceValueThatIsNotABooleanIsRefused() {
        for (String spec : List.of("none-v2;obsolescence=maybe", "none-v2;obsolescence=")) {
            assertThatThrownBy(() -> BundleSpec.parse(spec)).as(spec).isInstanceOf(HgRejectedException.class);
        }
    }
}
