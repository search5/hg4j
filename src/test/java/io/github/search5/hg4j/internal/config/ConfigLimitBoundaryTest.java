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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 C-15a: the five config reading limits (file 16 MiB, total 64 MiB, count 10000, line 1 MiB, value 4 MiB) and the include depth limit constant 200. Exceeding one gives {@code CONFIG}
 * with {@code limit} in the message. The earlier tests only asserted rejection of inputs far above a limit; these sit right at the boundary.
 */
class ConfigLimitBoundaryTest {
    private Path d;

    @BeforeEach
    void setUp() throws IOException {
        d = SafeFiles.newTempDir("cfglim");
        Files.createDirectories(d.resolve("repo/.hg"));
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(d);
    }

    private ConfigSet load() throws IOException {
        return ConfigLoader.load(Map.of("HGRCPATH", ""), d.resolve("repo")).config();
    }

    private void rejected(String what) {
        assertThatThrownBy(this::load).as(what).isInstanceOf(RepoFormatException.class).hasMessageContaining("limit")
                .satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONFIG));
    }

    private static byte[] commentFile(long size) {
        // comment lines of at most 1000 characters that make exactly size bytes (including the final newline)
        StringBuilder sb = new StringBuilder();
        String line = "#" + "x".repeat(998) + "\n";
        long left = size;
        while (left > line.length() + 2) {
            sb.append(line);
            left -= line.length();
        }
        sb.append('#').append("y".repeat((int) left - 2)).append('\n');
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    @Test
    void S03_C_15a_한도_상수는_명세_값과_같다() {
        assertThat(ConfigFileReader.MAX_FILE_BYTES).isEqualTo(16L * 1024 * 1024);
        assertThat(ConfigFileReader.MAX_TOTAL_BYTES).isEqualTo(64L * 1024 * 1024);
        assertThat(ConfigFileReader.MAX_FILES).isEqualTo(10000);
        assertThat(ConfigFileReader.MAX_LINE_CHARS).isEqualTo(1024 * 1024);
        assertThat(ConfigFileReader.MAX_VALUE_CHARS).isEqualTo(4 * 1024 * 1024);
        assertThat(ConfigFileReader.MAX_INCLUDE_DEPTH).isEqualTo(200);
    }

    /**
     * {@code ConfigFileReader.read} rejects a file when the include chain of the file being read (not counting itself) has {@code MAX_INCLUDE_DEPTH} or more files.
     * The repository config file is the first file of the chain, so a chain of 200 files (199 include levels) is accepted and one of 201 files is rejected.
     */
    @Test
    void S03_C_15a_include_사슬은_파일_200개까지_받고_201개째에서_거절한다() throws IOException {
        assertThat(ConfigFileReader.MAX_INCLUDE_DEPTH).isEqualTo(200);
        int limit = ConfigFileReader.MAX_INCLUDE_DEPTH;
        for (int files : new int[] {limit, limit + 1}) {
            // file 1 is the repository config file, file i (2 or more) is chain/f{i}; only the last file holds a value
            for (int i = 2; i <= files; i++) {
                Files.createDirectories(d.resolve("chain"));
                Files.writeString(d.resolve("chain/f" + i), i == files ? "[leaf]\nk=1\n" : "%include f" + (i + 1) + "\n");
            }
            Files.writeString(d.resolve("repo/.hg/hgrc"), "%include " + d.resolve("chain/f2") + "\n");
            if (files <= limit) {
                assertThat(load().get("leaf", "k")).as("파일 %d개", files).isEqualTo("1");
            } else {
                assertThatThrownBy(this::load).as("파일 %d개", files).isInstanceOf(RepoFormatException.class)
                        .hasMessageContaining("nested too deeply")
                        .satisfies(e -> assertThat(((RepoFormatException) e).kind()).isEqualTo(HgErrorKind.CONFIG));
            }
        }
    }

    @Test
    void S03_C_15a_설정_파일_하나는_16_MiB_까지_받고_한_바이트_넘으면_거절한다() throws IOException {
        Path rc = d.resolve("repo/.hg/hgrc");
        byte[] ok = commentFile(16L << 20);
        assertThat(ok).hasSize(16 << 20);
        Files.write(rc, ok);
        assertThat(load()).isNotNull();
        Files.write(rc, commentFile((16L << 20) + 1));
        rejected("16 MiB + 1");
    }

    @Test
    void S03_C_15a_줄_하나는_1_MiB_까지_받고_넘으면_거절한다() throws IOException {
        Path rc = d.resolve("repo/.hg/hgrc");
        Files.writeString(rc, "#" + "x".repeat((1 << 20) - 1 - 1) + "\n[a]\nk=1\n");
        assertThat(load().get("a", "k")).isEqualTo("1");
        Files.writeString(rc, "#" + "x".repeat((1 << 20) + 1) + "\n[a]\nk=1\n");
        rejected("1 MiB + 2");
    }

    @Test
    void S03_C_15a_이어지는_줄을_합친_값은_4_MiB_근처에서_끊긴다() throws IOException {
        Path rc = d.resolve("repo/.hg/hgrc");
        String chunk = " " + "v".repeat(1000) + "\n";
        StringBuilder small = new StringBuilder("[a]\nk =\n");
        for (long n = 0; n < (4L << 20) - 8192; n += chunk.length()) {
            small.append(chunk);
        }
        Files.writeString(rc, small);
        assertThat(load().get("a", "k")).isNotNull().hasSizeGreaterThan((4 << 20) - 20000);
        StringBuilder big = new StringBuilder("[a]\nk =\n");
        for (long n = 0; n < (4L << 20) + 8192; n += chunk.length()) {
            big.append(chunk);
        }
        Files.writeString(rc, big);
        rejected("값 4 MiB 초과");
    }

    @Test
    void S03_C_15a_읽는_파일_개수는_10000_근처에서_끊긴다() throws IOException {
        Path rc = d.resolve("repo/.hg/hgrc");
        for (int count : new int[] {9000, 10100}) {
            StringBuilder main = new StringBuilder();
            for (int i = 0; i < count; i++) {
                Path inc = d.resolve("inc/f" + i);
                Files.createDirectories(inc.getParent());
                Files.writeString(inc, "[a]\nk=" + i + "\n");
                main.append("%include ").append(inc).append('\n');
            }
            Files.writeString(rc, main.toString());
            if (count < 10000) {
                assertThat(load().get("a", "k")).isEqualTo(Integer.toString(count - 1));
            } else {
                rejected("파일 " + count);
            }
        }
    }

    @Test
    void S03_C_15a_포함한_파일_바이트의_합은_64_MiB_근처에서_끊긴다() throws IOException {
        Path rc = d.resolve("repo/.hg/hgrc");
        Path big = d.resolve("inc/big");
        Files.createDirectories(big.getParent());
        Files.write(big, commentFile(16L << 20));
        StringBuilder three = new StringBuilder();
        for (int i = 0; i < 3; i++) {
            three.append("%include ").append(big).append('\n');
        }
        Files.writeString(rc, three.toString());
        assertThat(load()).isNotNull(); // 48 MiB plus the body
        StringBuilder five = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            five.append("%include ").append(big).append('\n');
        }
        Files.writeString(rc, five.toString());
        rejected("80 MiB");
    }
}
