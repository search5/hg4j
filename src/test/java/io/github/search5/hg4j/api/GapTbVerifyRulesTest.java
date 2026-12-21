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
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Test coverage gaps in verify rules: S15 3.2 item 7 and D-6 (verify does not consult the user cache), V-8a (the same checks for every format). */
class GapTbVerifyRulesTest {
    @TempDir
    Path work;

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static VerifyReport verify(Path repo) throws Exception {
        try (Hg h = Hg.open(repo, options())) {
            return h.verify().call();
        }
    }

    private static TreeMap<String, Long> files(Path root) throws IOException {
        TreeMap<String, Long> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).filter(p -> !p.toString().contains("/cache/")).toList()) {
                out.put(root.relativize(p).toString(), Files.size(p));
            }
        }
        return out;
    }

    @Test
    void anLfsObjectThatIsOnlyInTheUserCacheIsMissing() throws Exception {
        Path repo = work.resolve("r");
        Hg.init().setDirectory(repo).setOptions(options()).call().close();
        Path cache = work.resolve("usercache");
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs =\n[lfs]\ntrack = all()\nusercache = " + cache
                + "\nurl = http://127.0.0.1:1/\n[experimental]\nlfs.disableusercache = false\n");
        try (Hg h = Hg.open(repo, options())) {
            h.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("t")).setMessage("m")
                    .addChange(new FileChange.Put("big", FileContent.of("object body\n".getBytes(StandardCharsets.US_ASCII)), null)).call();
        }
        assertThat(verify(repo).errorCount()).isZero();
        Path object;
        try (Stream<Path> s = Files.walk(repo.resolve(".hg/store/lfs/objects"))) {
            object = s.filter(Files::isRegularFile).findFirst().orElseThrow();
        }
        String oid = object.getParent().getFileName() + object.getFileName().toString();
        Files.createDirectories(cache);
        Files.deleteIfExists(cache.resolve(oid));
        Files.move(object, cache.resolve(oid));
        TreeMap<String, Long> before = files(repo);
        TreeMap<String, Long> cached = files(cache);
        VerifyReport r = verify(repo);
        assertThat(r.errorCount()).isPositive();
        assertThat(r.problems().toString()).contains("big");
        assertThat(files(repo)).isEqualTo(before);
        assertThat(files(cache)).isEqualTo(cached);
    }

    @Test
    void newerFormatsAreCheckedTheSameWay() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        String[][] formats = {{"format.use-dirstate-v2=yes", "dirstate-v2"},
            {"format.revlog-compression=zstd", "revlog-compression-zstd"},
            {"format.use-delta-info-flags=yes", "delta-info"},
            {"format.use-persistent-nodemap=yes", "persistent-nodemap"}};
        for (String[] f : formats) {
            Path repo = work.resolve(f[1]);
            assertThat(TestHg.run(work, "--config", f[0], "--config", "storage.dirstate-v2.slow-path=allow", "--config",
                    "storage.revlog.persistent-nodemap.slow-path=allow", "init", repo.toString()).rc()).as(f[1]).isZero();
            assertThat(Files.readString(repo.resolve(".hg/requires")) + Files.readString(repo.resolve(".hg/store/requires")))
                    .as(f[1]).contains(f[1].equals("delta-info") ? "delta-info" : f[1]);
            Files.writeString(repo.resolve(".hg/hgrc"),
                    "[storage]\ndirstate-v2.slow-path = allow\nrevlog.persistent-nodemap.slow-path = allow\n");
            Files.writeString(repo.resolve("a"), "a\n".repeat(200));
            TestHg.Out o = TestHg.run(repo, "commit", "-q", "-A", "-m", "a", "-u", "t");
            assertThat(o.rc()).as(f[1] + o.out()).isZero();
            VerifyReport clean = verify(repo);
            assertThat(clean.errorCount()).as(f[1] + clean.problems()).isZero();
            assertThat(clean.warningCount()).as(f[1] + clean.problems()).isZero();
            assertThat(new long[] {clean.changesets(), clean.fileRevisions(), clean.files()}).containsExactly(1, 1, 1);
            Path index = repo.resolve(".hg/store/data/a.i");
            byte[] raw = Files.readAllBytes(index);
            raw[raw.length - 1] ^= 1;
            Files.write(index, raw);
            assertThat(verify(repo).errorCount()).as(f[1] + " 손상").isPositive();
        }
    }

    /** S15 3.2 item 6: a working-copy parent missing from the changelog is a warning in dirstate-v2 as well. */
    @Test
    void anUnknownWorkingParentInDirstateV2IsAWarning() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path repo = work.resolve("v2");
        assertThat(TestHg.run(work, "--config", "format.use-dirstate-v2=yes", "--config", "storage.dirstate-v2.slow-path=allow",
                "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve(".hg/hgrc"), "[storage]\ndirstate-v2.slow-path = allow\n");
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(TestHg.run(repo, "commit", "-q", "-A", "-m", "a", "-u", "t").rc()).isZero();
        Path docket = repo.resolve(".hg/dirstate");
        byte[] raw = Files.readAllBytes(docket);
        int p1 = "dirstate-v2\n".length();
        raw[p1] ^= 1;
        Files.write(docket, raw);
        VerifyReport r = verify(repo);
        assertThat(r.errorCount()).isZero();
        assertThat(r.warningCount()).as(r.problems().toString()).isEqualTo(1);
    }

    /** The copy-source check (item 4) also runs for a revision whose info bit (0x0800 for a copy header) is set. */
    @Test
    void theCopySourceIsCheckedOnADeltaInfoRepositoryToo() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Path repo = work.resolve("di");
        assertThat(TestHg.run(work, "--config", "format.use-delta-info-flags=yes", "init", repo.toString()).rc()).isZero();
        Files.writeString(repo.resolve("a"), "a\n");
        assertThat(TestHg.run(repo, "commit", "-q", "-A", "-m", "a", "-u", "t").rc()).isZero();
        assertThat(TestHg.run(repo, "mv", "-q", "a", "b").rc()).isZero();
        assertThat(TestHg.run(repo, "commit", "-q", "-m", "b", "-u", "t").rc()).isZero();
        assertThat(verify(repo).errorCount()).isZero();
        Files.delete(repo.resolve(".hg/store/data/a.i"));
        VerifyReport r = verify(repo);
        assertThat(r.problems().toString()).contains("empty or missing copy source revlog");
    }
}
