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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/** S09 L-15a: LFS pointer text that arrives through a version 01 or 02 changegroup, which has no flags field. */
class LfsPointerWithoutFlagsHgTest {
    private static final String CONTENT = "real content\n";

    private static OpenOptions options() {
        return OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
    }

    private static String pointer() throws Exception {
        String oid = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(CONTENT.getBytes(StandardCharsets.UTF_8)));
        return "version https://git-lfs.github.com/spec/v1\noid sha256:" + oid + "\nsize " + CONTENT.length() + "\nx-is-binary 0\n";
    }

    private static byte[] bundle(Path work, String name, String text, String type) throws Exception {
        Path repo = work.resolve(name);
        assertThat(TestHg.run(work, "init", name).rc()).isZero();
        Files.writeString(repo.resolve("f"), text);
        assertThat(TestHg.run(repo, "commit", "-Aqm", "c", "-d", "0 0").rc()).isZero();
        Path out = work.resolve(name + ".hg");
        TestHg.Out o = TestHg.run(repo, "bundle", "--all", "--type", type, out.toString());
        assertThat(o.rc()).as(o.out()).isZero();
        return Files.readAllBytes(out);
    }

    /** Replaces the delta of file {@code f}'s revision in the changegroup with the whole {@code text} (the node stays the same). */
    private static byte[] rewriteFile(byte[] cg, int headerLength, String text) {
        ByteBuffer in = ByteBuffer.wrap(cg);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int groups = 0; // 0: changelog, 1: manifest, after that: files
        boolean named = false;
        while (in.hasRemaining()) {
            int len = in.getInt();
            if (len == 0) {
                out.writeBytes(new byte[4]);
                groups++;
                named = false;
                continue;
            }
            byte[] body = new byte[len - 4];
            in.get(body);
            if (groups >= 2 && !named) {
                named = true;
            } else if (groups >= 2) {
                byte[] t = text.getBytes(StandardCharsets.UTF_8);
                ByteBuffer b = ByteBuffer.allocate(headerLength + 12 + t.length);
                b.put(body, 0, headerLength).putInt(0).putInt(0).putInt(t.length).put(t);
                body = b.array();
            }
            out.writeBytes(ByteBuffer.allocate(4).putInt(body.length + 4).array());
            out.writeBytes(body);
        }
        return out.toByteArray();
    }

    private static byte[] withPointer(byte[] bundle, String type) throws Exception {
        if (type.endsWith("v1")) {
            byte[] magic = java.util.Arrays.copyOf(bundle, 6);
            assertThat(new String(magic, StandardCharsets.US_ASCII)).isEqualTo("HG10UN");
            byte[] cg = rewriteFile(java.util.Arrays.copyOfRange(bundle, 6, bundle.length), 80, pointer());
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.writeBytes(magic);
            o.writeBytes(cg);
            return o.toByteArray();
        }
        Bundle2Edit.Stream s = Bundle2Edit.parse(bundle);
        for (Bundle2Edit.P p : s.parts()) {
            if (p.type.equalsIgnoreCase("changegroup")) {
                assertThat(p.param("version")).isEqualTo("02");
                p.payload = rewriteFile(p.payload, 100, pointer());
            }
        }
        return Bundle2Edit.write(s);
    }

    private static Path lfsTarget(Path work, String name) throws Exception {
        assertThat(TestHg.run(work, "init", name).rc()).isZero();
        Path dst = work.resolve(name);
        Files.writeString(dst.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nusercache=" + work.resolve("uc") + "\n");
        return dst;
    }

    @ParameterizedTest
    @ValueSource(strings = {"none-v1", "none-v2"})
    void aPointerTextWhoseNodeIsNotItsOwnHashIsRefused(String type) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("l15a");
        try {
            Path file = work.resolve("bad.hg");
            Files.write(file, withPointer(bundle(work, "src", CONTENT, type), type));
            Path dst = lfsTarget(work, "dst");
            try (Hg hg = Hg.open(dst, options())) {
                assertThatThrownBy(() -> hg.unbundle().setSource(file).call()).hasMessageContaining("integrity");
            }
            assertThat(Files.exists(dst.resolve(".hg/store/00changelog.i"))).isFalse();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none-v1", "none-v2"})
    void aPointerShapedFileWithItsOwnNodeIsAnOrdinaryFile(String type) throws Exception {
        assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("l15a");
        try {
            Path file = work.resolve("ok.hg");
            Files.write(file, bundle(work, "src", pointer(), type));
            Path dst = lfsTarget(work, "dst");
            try (Hg hg = Hg.open(dst, options())) {
                var nodes = hg.unbundle().setSource(file).call().newNodes();
                assertThat(nodes).hasSize(1);
                assertThat(new String(hg.cat().setRevision(nodes.get(0)).setPath("f").call(), StandardCharsets.UTF_8))
                        .isEqualTo(pointer());
                assertThat(hg.lfsFiles().setRevision(new io.github.search5.hg4j.RevisionSelector.Rev(0))
                        .setMode(io.github.search5.hg4j.lfs.LfsMode.ALL).call()).isEmpty();
            }
            assertThat(Files.readString(dst.resolve(".hg/requires"))).doesNotContain("lfs");
            assertThat(Files.readString(dst.resolve(".hg/store/requires"))).doesNotContain("lfs");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
