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
package apiusage;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** The error branch of the sample {@code JFlow04Remote.classify} reads a filled {@code lockState()} for a lock timeout. */
class JFlow04RemoteLockTest {
    @Test
    void classifyShowsTheLockOwnerOfALockTimeout() throws Exception {
        Path root = SafeFiles.newTempDir("jflow04");
        try {
            OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allowLocalSources(true).build())
                    .limits(HgLimits.builder().lockTimeout(Duration.ZERO).build()).build());
            Hg.init().setDirectory(root.resolve("a")).setOptions(o).call().close();
            Hg.init().setDirectory(root.resolve("b")).setOptions(o).call().close();
            try (Hg b = Hg.open(root.resolve("b"), o)) {
                b.commit().setParent(new io.github.search5.hg4j.write.ParentSpec.Root()).setUser(new io.github.search5.hg4j.HgUser("t <t@example.org>"))
                        .setMessage("m").addChange(new io.github.search5.hg4j.write.FileChange.Put("f",
                                io.github.search5.hg4j.FileContent.of(new byte[] {1}), null)).call();
            }
            Files.createSymbolicLink(root.resolve("a/.hg/store/lock"), Path.of("otherhost:77"));
            try (Hg hg = Hg.open(root.resolve("a"), o)) {
                String r = JFlow04Remote.classify(hg, root.resolve("b").toString());
                assertThat(r).startsWith("locked ").contains("otherhost").contains("77").doesNotContain("null");
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
