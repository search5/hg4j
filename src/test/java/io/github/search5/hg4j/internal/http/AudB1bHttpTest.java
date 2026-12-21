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
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** Regression checks for HTTP transport deviations from S03 and S06 found when auditing against the spec: an unreadable {@code lfs.serve} value fails the LFS request, and query arguments count against the argument limit. */
class AudB1bHttpTest {
    private static Fakes.Res serve(Fakes.Req req, HgLimits limits, String hgrc) throws Exception {
        Path work = SafeFiles.newTempDir("audb1b-");
        try {
            Path repo = work.resolve("r");
            Files.move(Vectors.bundle("S05", "repos.tar.xz").freshCopy("W1-linear").resolve("W1-linear"), repo);
            Files.writeString(repo.resolve(".hg/hgrc"), hgrc);
            HgEnvironment.Builder env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", ""));
            if (limits != null) {
                env.limits(limits);
            }
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env.build()))) {
                HgHttpServer server = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
                Fakes.Res res = new Fakes.Res();
                server.service(req.proxy(), res.proxy());
                return res;
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void c20AnUnreadableLfsServeValueFailsTheLfsRequest() throws Exception {
        Fakes.Res r = serve(new Fakes.Req("GET", "/.hg/lfs/objects/" + "a".repeat(64), null), null,
                "[extensions]\nlfs =\n[experimental]\nlfs.serve = flase\n");
        assertThat(r.status).isEqualTo(500);
    }

    @Test
    void t20TheQueryArgumentsCountAgainstTheArgumentLimit() throws Exception {
        Fakes.Req req = new Fakes.Req("GET", "/", "cmd=lookup&key=" + "0".repeat(40)).header("X-HgArg-1", "x=" + "y".repeat(40));
        Fakes.Res r = serve(req, HgLimits.builder().requestArgumentMaxBytes(64).build(), "");
        assertThat(r.status).isEqualTo(413);
    }
}
