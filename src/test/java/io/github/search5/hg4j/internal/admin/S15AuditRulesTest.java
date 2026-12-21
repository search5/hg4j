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
package io.github.search5.hg4j.internal.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.common.Chunks;
import io.github.search5.hg4j.model.VerifyReport;
import io.github.search5.hg4j.repo.OptionCatalog;
import io.github.search5.hg4j.repo.ServerFeatures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** Boundary cases from S15 I-9, I-16, 11.2 and items 4 and 7 of 3.2 that were found by cross-checking the spec against the code: cleanup after a failed init, line breaks in configuration keys, clone-bundle format default, and LFS pointer verification. */
class S15AuditRulesTest {
    private Path work;

    @BeforeEach
    void setUp() throws Exception {
        work = SafeFiles.newTempDir("s15a");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(work);
    }

    @Test
    void anInitThatFailsAtTheConfigurationAlsoRemovesTheFoldersItCreated() {
        Path target = work.resolve("x/y/z");
        assertThatThrownBy(() -> Hg.init().setDirectory(target)
                .setInitialConfiguration(ServerFeatures.builder().lfsTrack("all()\nmore").build()).call())
                .isInstanceOf(HgException.class);
        assertThat(work.resolve("x")).doesNotExist();
        assertThat(work).exists();
    }

    @Test
    void aKeyOrSectionNameWithALineBreakCannotSmuggleAForbiddenSetting() throws Exception {
        Path repo = work.resolve("r");
        Hg.init().setDirectory(repo).call().close();
        try (Hg hg = Hg.open(repo)) {
            for (String[] key : new String[][] {{"ui", "a\nssh"}, {"ui", "a\rssh"}, {"a\nui", "ssh"}, {"ui", "a\0b"}}) {
                assertThatThrownBy(() -> hg.configure().setValue(key[0], key[1], "evil").call())
                        .isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.USAGE));
            }
        }
        assertThat(repo.resolve(".hg/hgrc")).doesNotExist();
    }

    @Test
    void theCloneBundleFormatOptionHasNoDefault() {
        assertThat(OptionCatalog.find("clone-bundle-formats").defaultValue()).isNull();
    }

    private static void hg(Path dir, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of("--config", "extensions.lfs=", "--config", "lfs.threshold=10",
                "--config", "format.revlog-compression=zlib", "--config", "lfs.usercache=" + dir.resolveSibling("cache")));
        all.addAll(List.of(args));
        TestHg.Out o = TestHg.run(dir, all.toArray(String[]::new));
        assertThat(o.rc()).as(String.join(" ", args) + ": " + o.out()).isZero();
    }

    private static String oid(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.US_ASCII)));
    }

    private Path lfsRepo() throws Exception {
        assumeTrue(TestHg.available());
        Path repo = work.resolve("lfs");
        Files.createDirectories(repo);
        hg(repo, "init", ".");
        Files.writeString(repo.resolve("a"), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");
        Files.writeString(repo.resolve("b"), "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n");
        hg(repo, "add", "a", "b");
        hg(repo, "commit", "-m", "one", "-u", "t", "-d", "0 0");
        return repo;
    }

    private static VerifyReport verify(Path repo) throws Exception {
        try (Hg hg = Hg.open(repo)) {
            return hg.verify().call();
        }
    }

    /** Replaces {@code from} with {@code to} in the pointer text of a one-revision inline index and rewrites it as an uncompressed chunk ({@code u}), updating the stored length. */
    private static void replaceInPointer(Path index, String from, String to) throws Exception {
        byte[] file = Files.readAllBytes(index);
        byte[] chunk = java.util.Arrays.copyOfRange(file, 64, file.length);
        byte[] text = Chunks.unchunk(chunk, 1 << 16);
        String old = new String(text, StandardCharsets.ISO_8859_1);
        assertThat(old).contains(from);
        byte[] changed = ("u" + old.replace(from, to)).getBytes(StandardCharsets.ISO_8859_1);
        byte[] out = java.util.Arrays.copyOf(file, 64 + changed.length);
        System.arraycopy(changed, 0, out, 64, changed.length);
        java.nio.ByteBuffer.wrap(out).putInt(8, changed.length);
        Files.write(index, out);
    }

    @Test
    void anLfsPointerToAnotherValidObjectFailsTheNodeCheck() throws Exception {
        Path repo = lfsRepo();
        assertThat(verify(repo).errorCount()).isZero();
        Path index = repo.resolve(".hg/store/data/a.i");
        replaceInPointer(index, oid("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n"), oid("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\n"));
        VerifyReport r = verify(repo);
        assertThat(r.errorCount()).isEqualTo(1);
        assertThat(r.problems().get(0).description()).contains("integrity check failed");
    }

    @Test
    void theCopySourceOfAnLfsRevisionIsCheckedAndACleanCopyPasses() throws Exception {
        Path repo = lfsRepo();
        hg(repo, "cp", "a", "c");
        hg(repo, "commit", "-m", "two", "-u", "t", "-d", "0 0");
        assertThat(verify(repo).errorCount()).isZero();
        Files.delete(repo.resolve(".hg/store/data/a.i"));
        assertThat(verify(repo).problems()).anyMatch(p -> p.target().equals("c") && p.description().contains("copy source"));
    }
}
