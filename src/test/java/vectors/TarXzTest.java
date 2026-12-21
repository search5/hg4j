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
package vectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZOutputStream;

/**
 * Tests of {@link TarXz}: extraction of files, directories and links, pax long paths, refusal of dangerous entries without
 * writing outside the destination, and extraction of a real reference bundle. Tar archives are built in memory by a small
 * helper that writes ustar and pax headers.
 */
class TarXzTest {
    /** Test helper that builds tar archives (ustar plus pax headers). */
    private static final class Tar {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Tar entry(String name, char type, String link, byte[] data, String pax) throws IOException {
            if (pax != null) {
                byte[] p = pax.getBytes(StandardCharsets.UTF_8);
                raw("PaxHeader/x", 'x', "", p);
            }
            raw(name, type, link, data);
            return this;
        }

        Tar file(String name, String content) throws IOException {
            return entry(name, '0', "", content.getBytes(StandardCharsets.UTF_8), null);
        }

        Tar dir(String name) throws IOException {
            return entry(name, '5', "", new byte[0], null);
        }

        Tar sym(String name, String target) throws IOException {
            return entry(name, '2', target, new byte[0], null);
        }

        Tar hard(String name, String target) throws IOException {
            return entry(name, '1', target, new byte[0], null);
        }

        private void raw(String name, char type, String link, byte[] data) throws IOException {
            byte[] h = new byte[512];
            put(h, 0, name, 100);
            put(h, 100, "0000644", 8);
            put(h, 108, "0000000", 8);
            put(h, 116, "0000000", 8);
            put(h, 124, String.format("%011o", data.length), 12);
            put(h, 136, "00000000000", 12);
            java.util.Arrays.fill(h, 148, 156, (byte) ' ');
            h[156] = (byte) type;
            put(h, 157, link, 100);
            put(h, 257, "ustar", 6);
            put(h, 263, "00", 2);
            int sum = 0;
            for (byte b : h) {
                sum += b & 0xff;
            }
            put(h, 148, String.format("%06o", sum), 7);
            out.write(h);
            out.write(data);
            out.write(new byte[(512 - data.length % 512) % 512]);
        }

        private static void put(byte[] h, int off, String s, int max) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(b, 0, h, off, Math.min(b.length, max));
        }

        byte[] bytes() throws IOException {
            out.write(new byte[1024]);
            return out.toByteArray();
        }

        Path xz(Path file) throws IOException {
            try (var o = new XZOutputStream(Files.newOutputStream(file), new LZMA2Options(1))) {
                o.write(bytes());
            }
            return file;
        }
    }

    private static String pax(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int len = body.getBytes(StandardCharsets.UTF_8).length;
        len += String.valueOf(len).length();
        if (String.valueOf(len).length() != String.valueOf(len - String.valueOf(len).length()).length()) {
            len++;
        }
        return len + body;
    }

    /** Files, folders, a dangling symbolic link and a hard link are extracted, and the hard link shares the file with its target. */
    @Test
    void 파일_폴더_링크를_푼다() throws Exception {
        Path work = SafeFiles.newTempDir("tx-");
        Path xz = new Tar().dir("r/").file("r/a.txt", "hello").sym("r/dangling", "$HOST:1").hard("r/b.txt", "r/a.txt")
                .xz(work.resolve("t.tar.xz"));
        Path dest = Files.createDirectory(work.resolve("out"));
        assertThat(TarXz.extract(xz, dest)).isEqualTo(4);
        assertThat(dest.resolve("r/a.txt")).hasContent("hello");
        assertThat(dest.resolve("r/b.txt")).hasContent("hello");
        assertThat(Files.isSameFile(dest.resolve("r/a.txt"), dest.resolve("r/b.txt"))).isTrue();
        assertThat(Files.readSymbolicLink(dest.resolve("r/dangling"))).isEqualTo(Path.of("$HOST:1"));
        SafeFiles.deleteTree(work);
    }

    /** A path longer than the ustar name field, given in a pax header, is honored. */
    @Test
    void pax_긴_경로를_읽는다() throws Exception {
        String longName = "d/" + "x".repeat(150) + ".txt";
        Path work = SafeFiles.newTempDir("tx-");
        Path xz = new Tar().entry("short", '0', "", "L".getBytes(StandardCharsets.UTF_8), pax("path", longName))
                .xz(work.resolve("t.tar.xz"));
        Path dest = Files.createDirectory(work.resolve("out"));
        TarXz.extract(xz, dest);
        assertThat(dest.resolve(longName)).hasContent("L");
        SafeFiles.deleteTree(work);
    }

    /** Entries that escape the destination (parent paths, absolute paths, writes through a symlink, hard links outside) are rejected with {@link IOException} and nothing is written outside. */
    @Test
    void 위험한_항목은_거절하고_밖에_쓰지_않는다() throws Exception {
        Path work = SafeFiles.newTempDir("tx-");
        Path outside = Files.createDirectory(work.resolve("outside"));
        byte[][] bad = {
            new Tar().file("../evil", "x").bytes(),
            new Tar().file("a/../../evil", "x").bytes(),
            new Tar().file("/abs-evil", "x").bytes(),
            new Tar().sym("link", outside.toString()).file("link/evil", "x").bytes(),
            new Tar().hard("h", "../outside/none").bytes(),
        };
        int i = 0;
        for (byte[] tar : bad) {
            Path dest = Files.createDirectory(work.resolve("out" + i++));
            assertThatThrownBy(() -> TarXz.extract(new ByteArrayInputStream(tar), dest)).isInstanceOf(IOException.class);
        }
        try (var s = Files.list(outside)) {
            assertThat(s.count()).isZero();
        }
        assertThat(work.resolve("evil")).doesNotExist();
        SafeFiles.deleteTree(work);
    }

    /** The real S16 reference bundle extracts to the expected 370 entries. */
    @Test
    void 정답_묶음을_푼다() throws Exception {
        Path work = SafeFiles.newTempDir("tx-");
        int n = TarXz.extract(Vectors.file("S16", "repos.tar.xz"), Files.createDirectory(work.resolve("o")));
        assertThat(n).isEqualTo(370);
        assertThat(work.resolve("o/absolute-file/.hg/requires")).isRegularFile();
        SafeFiles.deleteTree(work);
    }
}
