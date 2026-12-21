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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 C-20 (SP-i correction): when the value of a key the server reads has the wrong type, the wire server (HTTP) does not send {@code config error: <text>} to the client as hg does, but
 * fails with a short message that carries no internal information (no configuration key, value or path).
 */
class S03WireConfigErrorTest {
    @Test
    void S03_C_20_틀린_서버_설정_값은_HTTP_응답에_키와_값과_경로를_싣지_않고_실패한다() throws Exception {
        Path work = SafeFiles.newTempDir("s03c20");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Files.writeString(repo.resolve(".hg/hgrc"), "[server]\nuncompressed = maybe\n");
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
                boolean sawFailure = false;
                for (String cmd : new String[] {"capabilities", "hello", "heads"}) {
                    Fakes.Res res = new Fakes.Res();
                    s.service(new Fakes.Req("GET", "/", "cmd=" + cmd).proxy(), res.proxy());
                    String body = res.text();
                    assertThat(body).as(cmd).doesNotContain("config error").doesNotContain("maybe").doesNotContain("server.uncompressed")
                            .doesNotContain(work.toString());
                    sawFailure |= res.status >= 400;
                }
                assertThat(sawFailure).as("틀린 값을 쓰는 요청 하나는 실패한다(조용히 기본값을 쓰지 않는다)").isTrue();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** S03 C-24d: if, after the server was opened, the configuration requires an extension that cannot be loaded, capabilities answers 500 (as observed with hg serve) while heads still answers. */
    @Test
    void S03_C_24d_연_뒤에_생긴_필수_확장은_capabilities_만_500() throws Exception {
        Path work = SafeFiles.newTempDir("s03c24d");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
                assertThat(get(s, "capabilities").status).isEqualTo(200);
                Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nnosuchext =\nnosuchext:required = true\n");
                Fakes.Res caps = get(s, "capabilities");
                assertThat(caps.status).isEqualTo(500);
                assertThat(caps.text()).doesNotContain("nosuchext").doesNotContain(work.toString());
                assertThat(get(s, "heads").status).isEqualTo(200);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Fakes.Res get(HgHttpServer s, String cmd) throws Exception {
        Fakes.Res res = new Fakes.Res();
        s.service(new Fakes.Req("GET", "/", "cmd=" + cmd).proxy(), res.proxy());
        return res;
    }
}
