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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.VerifyReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Checks the sequential verify (V23 speed-up for large repositories) against the real hg. On repositories generated with
 * {@code hg debugbuilddag}, covering merges, branches and several revlog formats, the changeset, file-revision and file counts and
 * the exit status must equal those printed by {@code hg verify}. Skipped without hg.
 */
class VerifyBuildDagHgTest {
    private static final Pattern SUMMARY = Pattern.compile("checked (\\d+) changesets with (\\d+) changes to (\\d+) files");

    private void check(String tag, List<String> initConfig, String dag) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("vdag");
        try {
            java.util.ArrayList<String> init = new java.util.ArrayList<>(List.of("init"));
            for (String c : initConfig) {
                init.add("--config");
                init.add(c);
            }
            init.add("r");
            assertThat(TestHg.run(work, init.toArray(String[]::new)).rc()).isZero();
            Path r = work.resolve("r");
            TestHg.Out b = TestHg.run(r, "debugbuilddag", "-n", "-m", "-o", dag);
            assertThat(b.rc()).as(tag + " " + b.out()).isZero();
            TestHg.Out v = TestHg.run(r, "verify");
            assertThat(v.rc()).as(tag + " " + v.out()).isZero();
            Matcher m = SUMMARY.matcher(v.out());
            assertThat(m.find()).as(v.out()).isTrue();
            try (Hg hg = Hg.open(r)) {
                VerifyReport rep = hg.verify().call();
                assertThat(rep.errorCount()).as(tag + " " + rep.problems()).isZero();
                assertThat(new long[] {rep.changesets(), rep.fileRevisions(), rep.files()}).as(tag)
                        .containsExactly(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)), Long.parseLong(m.group(3)));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static final String DAG = "+300 :a +60 @x :b *a +60 :c /b +30 /c +60";

    @Test
    void 기본_형식() throws Exception {
        check("기본", List.of(), DAG);
    }

    @Test
    void generaldelta_없는_zlib_형식() throws Exception {
        check("옛 delta", List.of("format.usegeneraldelta=no", "format.revlog-compression=zlib"), DAG);
    }

    @Test
    void store_와_fncache_없는_옛_배치() throws Exception {
        check("옛 배치", List.of("format.usestore=no"), "+120 :a +30 @x :b *a +30 /b +20");
    }
}
