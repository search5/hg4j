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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.transport.BundleSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S08 R-66a: {@code all} ignores the base and cannot be combined with a destination (like {@code bundle -a} of hg 7.2). */
class BundleAllWithBaseHgTest {
    @Test
    void allIgnoresTheBaseAndRefusesADestination(@TempDir Path dir) throws Exception {
        assumeTrue(TestHg.available(), "hg 없음");
        Path repo = Files.createDirectory(dir.resolve("r"));
        run(repo, "init", ".");
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("f" + i), i + "\n");
            run(repo, "commit", "-A", "-m", "f" + i, "-u", "t", "-d", "0 0");
        }
        NodeId second = NodeId.fromHex(run(repo, "log", "-r", "1", "-T", "{node}"));
        try (Hg h = Hg.open(repo, OpenOptions.defaults())) {
            assertThat(h.bundle().setOutput(dir.resolve("a.hg")).setSpec(BundleSpec.parse("none-v2")).setAll(true)
                    .setBase(List.of(second)).call().changesetCount()).isEqualTo(3);
            assertThatThrownBy(() -> h.bundle().setOutput(dir.resolve("b.hg")).setAll(true).setDestinationPath(repo).call())
                    .isInstanceOfSatisfying(HgRejectedException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
        }
    }

    private static String run(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out().trim();
    }
}
