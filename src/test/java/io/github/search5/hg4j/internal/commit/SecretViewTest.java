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
package io.github.search5.hg4j.internal.commit;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.query.OpenRepo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/** S14 section 18 item 8: in the repository {@code secretview}, a {@code close} commit on each parent 1 to 4, tried in both views (with and without secret revisions). Not covered by the reference vectors. */
class SecretViewTest {
    private static String attempt(int rev, boolean includeSecret) throws Exception {
        Path work = Vectors.bundle("S14", "secret-repos.tar.xz").freshCopy("secretview");
        try {
            HgEnvironment env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build();
            OpenRepo open = OpenRepo.open(work.resolve("secretview"), env);
            try {
                CommitRequests.Commit r = new CommitRequests.Commit();
                r.parent = new CommitRequests.Parent.Rev(rev);
                r.user = "u".getBytes(StandardCharsets.UTF_8);
                r.message = "close".getBytes(StandardCharsets.UTF_8);
                r.time = 1700000000;
                r.close = true;
                r.includeSecret = includeSecret;
                CommitEngine.commit(open, r);
                return "ok";
            } catch (CommitException e) {
                return e.kind().name().toLowerCase();
            } finally {
                open.close();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 두_보기에서_부모_1에서_4까지의_close_결과() throws Exception {
        Map<String, String> got = new LinkedHashMap<>();
        for (int rev = 1; rev <= 4; rev++) {
            got.put("secret포함 " + rev, attempt(rev, true));
            got.put("기본 " + rev, attempt(rev, false));
        }
        assertThat(got).containsEntry("secret포함 4", "ok").containsEntry("secret포함 3", HgErrorKind.CLOSEHEAD.name().toLowerCase())
                .containsEntry("secret포함 1", "closehead").containsEntry("기본 3", "unknown").containsEntry("기본 4", "unknown")
                .containsEntry("기본 2", "ok").containsEntry("기본 1", "closehead");
        assertThat(HgErrorKind.valueOf("CLOSEHEAD")).isNotNull();
    }
}
