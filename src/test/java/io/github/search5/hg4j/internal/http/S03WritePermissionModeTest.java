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
 * S03 C-32 / D-6: even in the mode where the application handles permissions ({@code enforceWebPermissions(false)}), a write command sent with GET yields 405
 * {@code push requires POST request} and the repository stays unchanged; the method check, which comes before the read-only refusal (403) and authentication (401), does not depend on the mode.
 */
class S03WritePermissionModeTest {
    @Test
    void S03_C_32_D_6_enforce_false_에서도_GET_으로_쓰기_명령은_405() throws Exception {
        Path work = SafeFiles.newTempDir("s03c32");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            try (Hg hg = Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call()) {
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).allowAnonymousPush(true).build();
                for (String cmd : new String[] {"unbundle", "pushkey"}) {
                    Fakes.Res res = new Fakes.Res();
                    s.service(new Fakes.Req("GET", "/", "cmd=" + cmd + "&heads=" + "0".repeat(40)).proxy(), res.proxy());
                    assertThat(res.status).as(cmd).isEqualTo(405);
                    assertThat(res.text()).as(cmd).isEqualTo("0\npush requires POST request\n");
                }
            }
            try (var s = Files.walk(repo.resolve(".hg"))) {
                assertThat(s.filter(p -> p.getFileName().toString().equals("journal")).count()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void S03_W_2_권한을_통과하지_못한_요청에서는_훅이_돌지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("s03w2");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\nprewlock = echo prewlock >> .hg/hooklog\nprelock = echo prelock >> .hg/hooklog\n"
                    + "prepushkey = echo prepushkey >> .hg/hooklog\nprechangegroup = echo prechangegroup >> .hg/hooklog\n"
                    + "pretxnopen = echo pretxnopen >> .hg/hooklog\n");
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(true).build();
                for (String q : new String[] {"cmd=unbundle&heads=" + "0".repeat(40), "cmd=pushkey&namespace=bookmarks&key=a&old=&new=" + "0".repeat(40)}) {
                    Fakes.Res res = new Fakes.Res();
                    s.service(new Fakes.Req("POST", "/", q).body(new byte[0]).proxy(), res.proxy());
                    assertThat(res.status).as(q).isIn(401, 403);
                }
            }
            assertThat(Files.exists(repo.resolve(".hg/hooklog"))).as("거절한 요청에서 훅이 돌지 않았다").isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
