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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S05 W-22a gap: even when the linkrev of a file revision referenced by the manifest of a changeset to send lies outside the set
 * to send (the changeset of an invisible secret), the revision is still sent, and its linknode is a changeset inside the set to
 * send. Real hg {@code verify} must be clean on the receiving side (bundle file and fork).
 */
class S08W22aGapHgTest {
    private static String hg(Path dir, String... args) throws Exception {
        TestHg.Out o = TestHg.run(dir, args);
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
        return o.out().trim();
    }

    @Test
    void w22aAFileRevisionSharedWithASecretChangesetIsStillSentForTheVisibleOne() throws Exception {
        assumeTrue(TestHg.available(), "hg 가 없다");
        Path work = SafeFiles.newTempDir("w22a");
        try {
            Path src = work.resolve("src");
            Files.createDirectories(src);
            hg(src, "init", ".");
            Files.writeString(src.resolve("base"), "base\n");
            hg(src, "commit", "-A", "-m", "base", "-u", "t", "-d", "0 0");
            // a secret changeset adds content X to file f first (the filelog revision's linkrev belongs to the secret one)
            Files.writeString(src.resolve("f"), "shared content\n");
            hg(src, "commit", "-A", "-m", "secret first", "-u", "t", "-d", "1 0");
            hg(src, "phase", "--secret", "--force", "-r", ".");
            // a public changeset adds f with the same content on another branch (writing the same file revision again)
            hg(src, "update", "-q", "-r", "0");
            Files.writeString(src.resolve("f"), "shared content\n");
            hg(src, "commit", "-A", "-m", "public second", "-u", "t", "-d", "2 0");
            assertThat(hg(src, "log", "-r", "secret()", "-T", "{rev}")).isEqualTo("1");
            assertThat(hg(src, "debugindex", "f").lines().count()).as("filelog 에 개정이 하나(두 changeset 이 같은 파일 개정을 씀)").isEqualTo(2);
            Path bundle = work.resolve("b.hg");
            try (Hg h = Hg.open(src)) {
                assertThat(h.bundle().setOutput(bundle).setAll(true).call().written()).isTrue();
            }
            Path dst = work.resolve("dst");
            hg(work, "init", dst.toString());
            hg(dst, "unbundle", bundle.toString());
            TestHg.Out v = TestHg.run(dst, "verify", "-q");
            assertThat(v.rc()).as("bundle 을 적용한 저장소의 verify: " + v.out()).isZero();
            assertThat(hg(dst, "cat", "-r", "tip", "f")).isEqualTo("shared content");
            Path forked = work.resolve("forked");
            try (Hg h = Hg.open(src)) {
                h.fork().setDestination(forked).call();
            }
            TestHg.Out fv = TestHg.run(forked, "verify", "-q");
            assertThat(fv.rc()).as("fork 의 verify: " + fv.out()).isZero();
            assertThat(hg(forked, "cat", "-r", "tip", "f")).isEqualTo("shared content");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
