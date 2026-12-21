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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * {@code [extensions]} 의 이름 모양마다 {@code largefiles} 가 켜지는지가 실제 hg 7.2
 * ({@code debugextensions})와 같다(S03 C-24, C-24a).
 */
class ExtensionNameShapesHgTest {
    @Test
    void extensionNameShapesEnableTheSameExtensionsAsHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("extshape");
        try {
            Path repo = work.resolve("r");
            assertThat(TestHg.run(work, "init", repo.toString()).rc()).isZero();
            List<String> shapes = List.of("largefiles =", "hgext.largefiles =", "hgext/largefiles =", "hgext3rd.largefiles =",
                    "Largefiles =", "LARGEFILES =", "largefiles = !", "largefiles = !/some/path", "hgext.largefiles = !\nlargefiles =",
                    "largefiles = !\nhgext.largefiles =", "hgext.hgext.largefiles =", "mercurial.largefiles =",
                    "hgext.largefiles.largefiles =", "largefiles.py =", "largefiles =\nlargefiles = !", "largefiles =\n%unset largefiles");
            List<String> diffs = new ArrayList<>();
            int enabledByHg = 0;
            for (String shape : shapes) {
                Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\n" + shape + "\n");
                var r = TestHg.run(repo, "debugextensions", "-T", "{name}\\n");
                boolean hg = r.out().lines().anyMatch("largefiles"::equals);
                // 서버가 알리는 능력으로 본다: largefiles 가 켜지면 largefiles=serve 를 알린다
                var out = new java.io.ByteArrayOutputStream();
                try (Hg h = Hg.open(repo)) {
                    HgSshServer.builder(h, HgServerPolicy.defaults()).build().handle(
                            new java.io.ByteArrayInputStream("capabilities\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)), out,
                            new java.io.ByteArrayOutputStream(), false);
                }
                boolean ours = out.toString(java.nio.charset.StandardCharsets.ISO_8859_1).contains("largefiles=serve");
                enabledByHg += hg ? 1 : 0;
                if (hg != ours) {
                    diffs.add(shape.replace("\n", "\\n") + " hg=" + hg + " ours=" + ours);
                }
            }
            assertThat(enabledByHg).as("관찰이 켜짐과 꺼짐을 모두 봄").isBetween(1, shapes.size() - 1);
            assertThat(diffs).isEmpty();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
