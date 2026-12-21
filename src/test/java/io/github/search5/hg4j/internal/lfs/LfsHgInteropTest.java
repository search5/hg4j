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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.store.RequirementsFile;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Implementation tests for S01 F-65a plus S09 L-3 and L-9: the requirement line, the pointer text and the object
 * location written by this library must be readable by a real hg used as a black box. Both with the {@code store}
 * directory layout and with the older layout that has none, the real hg's {@code cat} and {@code verify} must pass.
 */
class LfsHgInteropTest {
    private static final byte[] DATA = "interop large content\nsecond line\n".getBytes(StandardCharsets.UTF_8);
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        Assumptions.assumeTrue(TestHg.available(), "실제 hg 가 없다");
        tmp = SafeFiles.newTempDir("s09-interop-");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    private Path commitPlain(String name, String... initConfig) throws Exception {
        Path repo = tmp.resolve(name);
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("init"));
        for (String c : initConfig) {
            args.add("--config");
            args.add(c);
        }
        args.add(repo.toString());
        assertThat(TestHg.run(tmp, args.toArray(String[]::new)).rc()).isZero();
        Files.write(repo.resolve("a"), DATA);
        TestHg.Out c = TestHg.run(repo, "commit", "-Aqm", "c", "-d", "0 0");
        assertThat(c.rc()).as(c.out()).isZero();
        return repo;
    }

    /** Replaces the stored text of an ordinary revision with the pointer and sets the flag 0x2000; the node is the hash of the real content, so it stays valid. */
    private static void turnIntoLfs(Path index, LfsPointer pointer) throws IOException {
        byte[] old = Files.readAllBytes(index);
        assertThat(old[3] & 1).as("inline revlog").isEqualTo(1);
        byte[] text = pointer.toBytes();
        byte[] out = new byte[64 + 1 + text.length];
        System.arraycopy(old, 0, out, 0, 64);
        out[6] = 0x20;
        out[7] = 0;
        ByteBuffer.wrap(out).putInt(8, 1 + text.length).putInt(12, text.length);
        out[64] = 'u';
        System.arraycopy(text, 0, out, 65, text.length);
        Files.write(index, out);
    }

    private void check(Path repo, Path index, String expectedObjectFolder) throws Exception {
        String oid = LfsObjectDirTest.sha256(DATA);
        LfsPointer pointer = LfsPointer.forContent(oid, DATA.length, false, null, null);
        turnIntoLfs(index, pointer);
        RepoLayout layout = RepoLayout.open(repo);
        assertThat(RequirementsFile.add(layout, "lfs")).isTrue();
        LfsObjectDir dir = LfsObjectDir.of(layout);
        assertThat(dir.root()).isEqualTo(repo.resolve(expectedObjectFolder));
        dir.put(oid, new ByteArrayInputStream(DATA), DATA.length, -1);
        assertThat(dir.path(oid)).exists();

        assertThat(RepoLayout.open(repo).requirements()).contains("lfs");

        String[] common = {"--config", "experimental.lfs.disableusercache=true", "--config", "lfs.usercache=" + tmp.resolve("uc")};
        java.util.List<String> bins = new java.util.ArrayList<>(java.util.List.of("/usr/bin/hg"));
        if (TestHg.rustAvailable()) {
            bins.add(TestHg.RUST);
        }
        for (String bin : bins) {
            java.util.List<String> cat = new java.util.ArrayList<>(java.util.List.of(common));
            cat.addAll(java.util.List.of("cat", "-r", "0", "a"));
            TestHg.Out c = TestHg.runWith(bin, repo, cat.toArray(String[]::new));
            assertThat(c.rc()).as(bin + " " + c.out()).isZero();
            assertThat(c.out()).as(bin).isEqualTo(new String(DATA, StandardCharsets.UTF_8));
            java.util.List<String> verify = new java.util.ArrayList<>(java.util.List.of(common));
            verify.add("verify");
            TestHg.Out v = TestHg.runWith(bin, repo, verify.toArray(String[]::new));
            assertThat(v.rc()).as(bin + " " + v.out()).isZero();
        }
    }

    @Test
    void layoutWithStore() throws Exception {
        Path repo = commitPlain("withstore");
        check(repo, repo.resolve(".hg/store/data/a.i"), ".hg/store/lfs/objects");
        assertThat(Files.readString(repo.resolve(".hg/store/requires"))).contains("lfs\n");
    }

    @Test
    void oldLayoutWithoutStoreKeepsEveryRequiresLine() throws Exception {
        Path repo = commitPlain("old", "format.usestore=false", "format.usefncache=false", "format.dotencode=false");
        java.util.List<String> before = Files.readAllLines(repo.resolve(".hg/requires"));
        assertThat(before).doesNotContain("store");
        check(repo, repo.resolve(".hg/data/a.i"), ".hg/lfs/objects");
        java.util.List<String> after = Files.readAllLines(repo.resolve(".hg/requires"));
        assertThat(after).containsAll(before).hasSize(before.size() + 1).contains("lfs");
    }

    @Test
    void ourPointerTextIsTheCanonicalOne() throws Exception {
        TreeMap<String, byte[]> extra = new TreeMap<>();
        extra.put("x-is-binary", new byte[] {'0'});
        String oid = LfsObjectDirTest.sha256(DATA);
        assertThat(LfsPointer.forContent(oid, DATA.length, false, null, null).toBytes())
                .isEqualTo(LfsPointer.of(oid, DATA.length, extra).toBytes());
    }
}
