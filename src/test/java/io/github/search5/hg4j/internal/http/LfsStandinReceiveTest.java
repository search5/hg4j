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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Bundle2Edit;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 G-18: the check applied when receiving a standin stored through LFS looks at both the standin object and the large file. */
class LfsStandinReceiveTest {
    private static final String BIG = "the large content\n";

    @Test
    void bothTheStandinObjectAndTheLargefileAreRequired() throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("lfsrecv");
        try {
            String rc = "[extensions]\nlfs=\nlargefiles=\n[lfs]\ntrack=all()\nusercache=" + work.resolve("lfscache")
                    + "\n[largefiles]\nusercache=" + work.resolve("largecache") + "\n";
            Path src = work.resolve("src");
            assertThat(TestHg.run(work, "init", "src").rc()).isZero();
            Files.writeString(src.resolve(".hg/hgrc"), rc);
            Files.writeString(src.resolve("a.big"), BIG);
            assertThat(TestHg.run(src, "add", "--large", "a.big").rc()).isZero();
            assertThat(TestHg.run(src, "commit", "-m", "one").rc()).isZero();
            assertThat(TestHg.run(src, "--config", "lfs.url=null://", "bundle", "--all", "--type", "none-v2", "-q", work.resolve("b.hg").toString()).rc()).isZero();
            byte[] bundle = asPush(Files.readAllBytes(work.resolve("b.hg")));

            Path srv = work.resolve("srv");
            assertThat(TestHg.run(work, "--config", "format.use-persistent-nodemap=false", "init", "srv").rc()).isZero();
            Files.writeString(srv.resolve(".hg/hgrc"), "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlfs=\nlargefiles=\n"
                    + "[lfs]\nusercache=" + work.resolve("srvlfscache") + "\n");
            Path object;
            try (var s = Files.walk(src.resolve(".hg/store/lfs/objects"))) {
                object = s.filter(Files::isRegularFile).findFirst().orElseThrow();
            }
            Path target = srv.resolve(".hg/store/lfs/objects").resolve(object.getParent().getFileName().toString())
                    .resolve(object.getFileName().toString());
            Path large;
            try (var s = Files.list(src.resolve(".hg/largefiles"))) {
                // the working-copy dirstate in the same directory may be listed first (order depends on the file system), so pick only the object name
                large = s.filter(p -> p.getFileName().toString().matches("[0-9a-f]{40}")).findFirst().orElseThrow();
            }
            try (Hg hg = Hg.open(srv);
                    var c = new MiniContainer(S06HttpVectorTest.buildServer(hg, Map.of("enforce", 1L, "anon", 1L))::service)) {
                // standin object missing
                assertThat(push(c.port(), bundle)).contains("lfs object").contains(".hglf/a.big");
                // standin object present but large file missing
                Files.createDirectories(target.getParent());
                Files.copy(object, target);
                assertThat(push(c.port(), bundle)).contains("largefile object").contains("a.big");
                assertThat(Files.exists(srv.resolve(".hg/store/00changelog.i"))).isFalse();
                Files.createDirectories(srv.resolve(".hg/largefiles"));
                Files.copy(large, srv.resolve(".hg/largefiles").resolve(large.getFileName().toString()));
                assertThat(push(c.port(), bundle)).startsWith("HG20").doesNotContainIgnoringCase("error:abort");
                assertThat(Files.exists(srv.resolve(".hg/store/00changelog.i"))).isTrue();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** Turns a bundle file into a push request body, with a leading {@code replycaps} part announcing what can be answered. */
    private static byte[] asPush(byte[] file) {
        Bundle2Edit.Stream s = Bundle2Edit.parse(file);
        Bundle2Edit.P caps = new Bundle2Edit.P();
        caps.type = "replycaps";
        caps.id = 100;
        caps.payload = "HG20\nchangegroup=01,02,03\nerror=abort\n".getBytes(StandardCharsets.US_ASCII);
        s.parts().add(0, caps);
        return Bundle2Edit.write(s);
    }

    private static String push(int port, byte[] bundle) throws Exception {
        return RawHttp.send(port, "POST", "/?cmd=unbundle&heads=666f726365",
                List.<String[]>of(new String[] {"Content-Type", "application/mercurial-0.1"}), bundle).text();
    }
}
