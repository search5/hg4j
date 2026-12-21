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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import io.github.search5.hg4j.spi.HgEvent;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Events from a repository that the SSH server opens anew for each request also carry the display name of the {@code
 * Hg} the application opened (the HTTP counterpart is ServerEventDisplayNameTest).
 */
class SshEventDisplayNameTest {
    private static String arg(String name, String value) {
        return name + " " + value.length() + "\n" + value;
    }

    @Test
    void skippedPullBundleLinesOverSshCarryTheDisplayName() throws Exception {
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        Path tmp = SafeFiles.newTempDir("ssh-display-");
        try {
            Path repo = tmp.resolve("r");
            Files.move(Vectors.bundle("S05", "repos.tar.xz").freshCopy("W1-linear").resolve("W1-linear"), repo);
            Files.writeString(repo.resolve(".hg/pullbundles.manifest"), "pb.hg heads=zz\n../x.hg heads=" + "a".repeat(40) + "\n",
                    StandardCharsets.UTF_8);
            HgEnvironment env = HgEnvironment.builder().eventListener(events::add).build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env).displayName("team/served-ssh"))) {
                String input = "protocaps\n" + arg("caps", "partial-pull") + "getbundle\n* 3\n"
                        + arg("bundlecaps", "HG20,bundle2=HG20%0Achangegroup%3D02") + arg("common", "0".repeat(40))
                        + arg("heads", "bad81ee0f28c44af83e0a2de782d0e667afbcfd7");
                HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(
                        new ByteArrayInputStream(input.getBytes(StandardCharsets.ISO_8859_1)), new ByteArrayOutputStream(), null, false);
            }
            assertThat(events).filteredOn(e -> "pullbundles".equals(e.attributes().get("source"))).extracting(e -> e.attributes().get("line")
                    + ":" + e.attributes().get("reason")).containsExactly("1:malformed", "2:outside-hg");
            assertThat(events).filteredOn(e -> "pullbundles".equals(e.attributes().get("source")))
                    .allSatisfy(e -> assertThat(e.repositoryDisplayName()).isEqualTo("team/served-ssh"));
        } finally {
            SafeFiles.deleteTree(tmp);
        }
    }
}
