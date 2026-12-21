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
package io.github.search5.hg4j.internal.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.api.Hg;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** A receive temporary file left by a process that died during a pull is deleted by the next {@code recover} (S08 R-111a). */
class PullSpoolCleanupTest {
    private static void sh(Path dir, String script) throws Exception {
        ProcSupport.Out o = ProcSupport.run(ProcSupport.env(new ProcessBuilder("bash", "-c", "set -e; " + script), dir), 60);
        assertThat(o.rc()).as(o.out()).isZero();
    }

    private static List<String> leftovers(Path repo) throws Exception {
        try (Stream<Path> s = Files.list(repo.resolve(".hg"))) {
            return s.map(p -> String.valueOf(p.getFileName())).filter(n -> n.startsWith("pull-")).toList();
        }
    }

    @Test
    void recoverRemovesTheReceivedBundleOfAKilledPull() throws Exception {
        assumeThat(ProcSupport.hgAvailable()).isTrue();
        Path root = SafeFiles.newTempDir("psp");
        try {
            sh(root, "hg init source; cd source; echo a>a; hg add a; hg commit -m one; cd ..; hg init target");
            Path target = root.resolve("target");
            Files.writeString(target.resolve(".hg/hgrc"), "[hooks]\npretxnchangegroup = kill -9 $PPID\n");
            ProcSupport.Out o = ProcSupport.java(ProcSupport.Child.class, "pull", target.toString(), root.resolve("source").toString());
            assertThat(o.rc()).as(o.out()).isEqualTo(137);
            assertThat(leftovers(target)).isNotEmpty();
            Files.delete(target.resolve(".hg/hgrc"));
            try (Hg hg = Hg.open(target, ProcSupport.options())) {
                hg.recover().call();
            }
            assertThat(leftovers(target)).isEmpty();
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
