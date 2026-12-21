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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer.Compression;
import io.github.search5.hg4j.internal.exchange.BundleMaker;
import io.github.search5.hg4j.internal.exchange.StreamClone;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.SafeFiles;

/**
 * Wiring test: from the layout of a repository opened with the public API {@code Hg.open}, builds an S04 bundle and a stream bundle and checks that
 * real hg (a black box) reads them. It uses the internal write tools ({@code BundleMaker}, {@code StreamClone}) directly instead of going through the public {@code Hg.bundle()}.
 */
class OpenedRepoExchangeTest {
    private static String hg(Path cwd, String... args) throws Exception {
        TestHg.Out o = TestHg.run(cwd, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    private static Path makeRepo(Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        hg(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false");
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("f" + (i % 2)), "line " + i + "\n".repeat(1) + "x".repeat(2000 * (i + 1)) + "\n",
                    StandardCharsets.UTF_8);
            hg(repo, "-R", repo.toString(), "ci", "-qAm", "c" + i, "-d", "0 0", "-u", "t");
        }
        return repo;
    }

    private static void assertHgReads(Path dir, Path file, List<String> nodes) throws Exception {
        Path dst = Files.createTempDirectory(dir, "dst-");
        hg(dir, "init", dst.toString());
        hg(dst, "-R", dst.toString(), "unbundle", file.toString());
        assertThat(hg(dst, "-R", dst.toString(), "log", "-T", "{node}\\n").lines().toList()).containsExactlyInAnyOrderElementsOf(nodes);
        hg(dst, "-R", dst.toString(), "verify");
    }

    @Test
    void bundlesAndStreamOfAnOpenedRepoAreReadByRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("link-s04-s11");
        try {
            Path repo = makeRepo(dir);
            List<String> nodes = new ArrayList<>(hg(repo, "-R", repo.toString(), "log", "-r", "0:tip", "-T", "{node}\\n").lines().toList());
            try (Hg opened = Hg.open(repo)) {
                assertThat(opened.tip().call().toHex()).isEqualTo(nodes.get(nodes.size() - 1));
                RepoLayout layout = ((HgImpl) opened).repo().layout();
                List<byte[]> raw = nodes.stream().map(Hex::decode).toList();
                for (String spec : new String[] {"none-v2", "gzip-v2", "bzip2-v2", "zstd-v2", "none-v3", "bzip2-v1"}) {
                    Path out = dir.resolve("b-" + spec + ".hg");
                    assertThat(BundleMaker.make(layout, spec, raw, n -> 0, out)).isTrue();
                    assertHgReads(dir, out, nodes);
                }
                Path s = dir.resolve("stream.hg");
                try (OutputStream o = new BufferedOutputStream(Files.newOutputStream(s))) {
                    StreamClone.writeBundle(layout, Compression.NONE, o, 0);
                }
                assertHgReads(dir, s, nodes);
                // queries still work after opening through a handle that was kept open (nothing is written)
                assertThat(opened.tip().call().toHex()).isEqualTo(nodes.get(nodes.size() - 1));
            }
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
