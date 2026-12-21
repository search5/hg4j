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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.spi.HgEvent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Events from a repository the server opens afresh for each request carry the display name and detail properties of the application's own {@code Hg} (S05 W-31). */
class ServerEventDisplayNameTest {
    @Test
    void skippedPullBundleLinesCarryTheDisplayNameLineAndReason() throws Exception {
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        Path repo = S06Scenes.unpack(Map.of("repo", "W1-linear", "hgrc", ServerFixture.BASE_RC), S06Scenes.repos());
        Path work = repo.getParent();
        try {
            Files.writeString(repo.resolve(".hg/pullbundles.manifest"), "pb.hg heads=zz\n../x.hg heads=" + "a".repeat(40) + "\n",
                    StandardCharsets.UTF_8);
            HgEnvironment env = HgEnvironment.builder().eventListener(events::add).build();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env).displayName("team/served"))) {
                assertThat(hg.displayName()).isEqualTo("team/served");
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
                Fakes.Res res = new Fakes.Res();
                s.service(new Fakes.Req("GET", "/", "cmd=getbundle&common=" + "0".repeat(40)
                        + "&heads=bad81ee0f28c44af83e0a2de782d0e667afbcfd7&bundlecaps=HG20,bundle2%3DHG20%250Achangegroup%253D02")
                        .header("X-HgProto-1", "0.1 0.2 comp=zlib partial-pull").proxy(), res.proxy());
            }
            assertThat(events).filteredOn(e -> "pullbundles".equals(e.attributes().get("source"))).extracting(e -> e.attributes().get("line")
                    + ":" + e.attributes().get("reason")).containsExactly("1:malformed", "2:outside-hg");
            assertThat(events).filteredOn(e -> "pullbundles".equals(e.attributes().get("source")))
                    .allSatisfy(e -> assertThat(e.repositoryDisplayName()).isEqualTo("team/served"));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
