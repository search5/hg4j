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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.spi.HgEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Ignoring an {@code .hg/hgrc} owned by an untrusted owner as a whole raises a WARNING notice (S03 C-23, design HgEvent: kind=untrusted-config, no path). */
class UntrustedConfigEventTest {
    private static List<HgEvent> open(Path repo, String displayName, Map<String, String> env) throws Exception {
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        var e = HgEnvironment.builder().environmentVariables(env).eventListener(events::add).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(e).displayName(displayName))) {
            h.tip().call();
        }
        return events;
    }

    private static Path repoWithForeignHgrc(Path work) throws Exception {
        Path repo = work.resolve("r");
        Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(
                HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "")).build())).call().close();
        Path foreign = Path.of("/etc/hosts"); // a readable file owned by another owner (root)
        assumeTrue(Files.isReadable(foreign) && !Files.getOwner(foreign).getName().equals(Files.getOwner(work).getName()),
                "다른 소유자의 읽을 수 있는 파일이 없다");
        Files.deleteIfExists(repo.resolve(".hg/hgrc"));
        Files.createSymbolicLink(repo.resolve(".hg/hgrc"), foreign);
        return repo;
    }

    @Test
    void anUntrustedRepositoryHgrcIsReportedWithoutPathsAndOptionallySilenced() throws Exception {
        Path work = SafeFiles.newTempDir("untr");
        try {
            Path repo = repoWithForeignHgrc(work);
            List<HgEvent> events = open(repo, "team/repo", Map.of("HGRCPATH", ""));
            assertThat(events).filteredOn(e -> "untrusted-config".equals(e.attributes().get("kind"))).hasSize(1).allSatisfy(e -> {
                assertThat(e.kind()).isEqualTo(HgEvent.Kind.WARNING);
                assertThat(e.repositoryDisplayName()).isEqualTo("team/repo");
                assertThat(e.message()).doesNotContain(work.toString()).doesNotContain("/etc");
                assertThat(e.attributes().get("file")).isEqualTo("hgrc");
            });
            Path rc = work.resolve("rc");
            Files.writeString(rc, "[ui]\nreport_untrusted = false\n");
            assertThat(open(repo, null, Map.of("HGRCPATH", rc.toString()))).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
