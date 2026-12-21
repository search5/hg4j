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
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 wiring point: settings written through {@code Hg.configure().setServerFeatures(...)} take effect immediately in
 * the same {@code Hg} handle's {@code config()} and in the server built on that handle (the advertisement options of
 * S15 11.2 and S03 section 5), without reopening the handle.
 */
class ServerFeaturesWiringTest {
    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    @Test
    void featuresWrittenThroughConfigureShowUpInConfigAndServedAnswersOnTheSameHandle() throws Exception {
        Path work = SafeFiles.newTempDir("sfw");
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options()).call();
                MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, HgServerPolicy.defaults())
                        .enforceWebPermissions(true).build().service(req, res))) {
            String before = RawHttp.get(c.port(), "/?cmd=listkeys&namespace=phases").text();
            assertThat(before).as("공개 서버가 기본이다").contains("publishing");
            assertThat(hg.config().get("phases", "publish")).isNull();

            hg.configure().setServerFeatures(ServerFeatures.builder().publishing(false).streamClone(false).build()).call();

            assertThat(hg.config().get("phases", "publish")).isIn("false", "no");
            assertThat(hg.config().get("server", "uncompressed")).isIn("false", "no");
            assertThat(RawHttp.get(c.port(), "/?cmd=listkeys&namespace=phases").text()).as("같은 핸들 위의 서버가 곧바로 따른다")
                    .doesNotContain("publishing");
            assertThat(RawHttp.get(c.port(), "/?cmd=capabilities").text()).as("stream 광고도 꺼진다").doesNotContain("stream");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
