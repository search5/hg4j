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
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S05 W-37c: the name of an inline bundle is the file name taken byte for byte from the request (non-ASCII and non-UTF-8 included; as observed on hg 7.2 over HTTP). */
class InlineBundleByteNamesTest {
    @Test
    void namesAreTheRequestBytes() throws Exception {
        Path work = SafeFiles.newTempDir("w37c");
        try {
            Path repo = work.resolve("r");
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            Hg.init().setDirectory(repo).setOptions(OpenOptions.defaults().environment(env)).call().close();
            Path cache = Files.createDirectories(repo.resolve(".hg/bundle-cache"));
            // byte names cannot be created from Java strings, so use a shell; the last entry is a link pointing outside
            Files.writeString(work.resolve("outside"), "secret");
            Process p = new ProcessBuilder("bash", "-c", "set -e; cd \"$1\"; printf abc > $'x\\xff.hg'; printf de > $'\\xc3\\xa9.hg';"
                    + " mkdir $'d\\xfe'; printf f > $'d\\xfe/y'; ln -s \"$2\" $'l\\xfd'", "sh", cache.toString(),
                    work.resolve("outside").toString()).inheritIO().start();
            assertThat(p.waitFor()).isZero();
            try (Hg hg = Hg.open(repo, OpenOptions.defaults().environment(env))) {
                HgHttpServer s = HgHttpServer.builder(hg, HgServerPolicy.defaults()).enforceWebPermissions(false).build();
                assertThat(body(s, "x%FF.hg")).isEqualTo("\u0003abc");
                assertThat(body(s, "%C3%A9.hg")).isEqualTo("\u0002de");
                assertThat(body(s, "d%FE%2Fy")).isEqualTo("\u0001f");
                for (String bad : new String[] {"%E9.hg", "x%C3%BF.hg", "l%FD", "d%FE", "d%FE%2F..%2F..%2Fhgrc"}) {
                    Fakes.Res res = get(s, bad);
                    assertThat(res.status).as(bad).isGreaterThanOrEqualTo(400);
                    assertThat(res.text()).as(bad).doesNotContain("secret").doesNotContain(work.toString());
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static Fakes.Res get(HgHttpServer s, String path) throws Exception {
        Fakes.Res res = new Fakes.Res();
        s.service(new Fakes.Req("GET", "/", "cmd=get_cached_bundle_inline&path=" + path).proxy(), res.proxy());
        return res;
    }

    private static String body(HgHttpServer s, String path) throws Exception {
        Fakes.Res res = get(s, path);
        assertThat(res.status).as(path).isEqualTo(200);
        return new String(new InflaterInputStream(new ByteArrayInputStream(res.body.toByteArray())).readAllBytes(),
                StandardCharsets.ISO_8859_1);
    }
}
