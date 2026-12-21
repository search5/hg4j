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
package io.github.search5.hg4j.internal.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S01 2.2, S02 A-28: checks the hash rule for long names with an extension other than {@code .i} or {@code .d} (backup {@code .bck}) and for
 * temporary {@code data-s/} names against real hg 7.2 and Rust 7.2.4. When an inline revision file is split, the pre-close hook
 * ({@code pretxnclose}) copies {@code journal}, {@code journal.backupfiles} and the store file list, and for every unencoded path in that list the test
 * checks that the store path computed by this library is a file that really exists at hook time. A file name containing a line feed is
 * rejected by {@code commit} (by both hg implementations; {@code 0x00} is not allowed in file names by the file system).
 */
@Tag("slow")
class StoreNameHgDifferentialTest {
    private static final String[] NAMES = {
        "a".repeat(114),
        "a".repeat(113),
        "A".repeat(57),
        "d/" + "b".repeat(130),
        "x.i/" + "c".repeat(120),
        "Dir.d/Sub.hg/" + "Q".repeat(70) + ".txt",
        ".hidden-" + "h".repeat(120),
        "aux/" + "e".repeat(130) + ".extension.bin",
        "abcdefgh/".repeat(8) + "y".repeat(100),
        "ü".repeat(60) + "/f",
        "w".repeat(100) + "." + "z".repeat(30),
        "spaced name/" + "s ".repeat(60),
    };

    private static List<String> hgs() {
        List<String> l = new ArrayList<>(List.of("/usr/bin/hg"));
        if (TestHg.rustAvailable()) {
            l.add(TestHg.RUST);
        }
        return l;
    }

    private static Set<String> listing(Path file) throws Exception {
        Set<String> s = new TreeSet<>();
        for (String line : Files.readString(file, StandardCharsets.ISO_8859_1).split("\n")) {
            if (line.startsWith(".hg/store/")) {
                s.add(line.substring(".hg/store/".length()));
            }
        }
        return s;
    }

    private static List<String> loggedPaths(Path file) throws Exception {
        List<String> out = new ArrayList<>();
        for (String line : Files.readString(file, StandardCharsets.ISO_8859_1).split("\n")) {
            for (String f : line.split("\0")) {
                if (f.startsWith("data/") || f.startsWith("data-s/") || f.startsWith("meta/") || f.startsWith("meta-s/")) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    @Test
    void 긴_이름의_분리_임시_이름과_백업_이름이_두_hg_가_만든_파일_이름과_같다() throws Exception {
        assumeTrue(TestHg.available());
        int checked = 0;
        boolean sawTemp = false;
        boolean sawBackup = false;
        for (String hg : hgs()) {
            for (String name : NAMES) {
                Path work = SafeFiles.newTempDir("snd");
                try {
                    assertThat(TestHg.runWith(hg, work, "init", "r").rc()).isZero();
                    Path repo = work.resolve("r");
                    Path ls = work.resolve("ls.txt");
                    Path jb = work.resolve("jbf.bin");
                    Path j = work.resolve("j.bin");
                    Files.writeString(repo.resolve(".hg/hgrc"), "[hooks]\npretxnclose.snd = sh -c 'find .hg/store -type f > "
                            + ls + "; cp .hg/store/journal.backupfiles " + jb + "; cp .hg/store/journal " + j + "'\n");
                    Path file = repo.resolve(name);
                    Files.createDirectories(file.getParent());
                    Files.writeString(file, "small\n");
                    assertThat(TestHg.runWith(hg, repo, "commit", "-A", "-q", "-m", "1").rc()).isZero();
                    byte[] big = new byte[200_000];
                    new java.util.Random(7).nextBytes(big);
                    Files.write(file, big);
                    TestHg.Out c = TestHg.runWith(hg, repo, "commit", "-q", "-m", "2");
                    assertThat(c.rc()).as(c.out()).isZero();
                    Set<String> present = listing(ls);
                    List<String> logged = new ArrayList<>(loggedPaths(jb));
                    logged.addAll(loggedPaths(j));
                    assertThat(logged).as(hg + " " + name + " 목록").isNotEmpty();
                    for (String logical : logged) {
                        String expect = new String(StorePathEncoder.encodeLogical(logical.getBytes(StandardCharsets.ISO_8859_1),
                                StoreLayout.FNCACHE_DOTENCODE), StandardCharsets.ISO_8859_1);
                        assertThat(present).as(hg + " 이름 " + name.length() + "자 논리 경로 " + logical + " 계산 " + expect)
                                .contains(expect);
                        checked++;
                        sawTemp |= logical.startsWith("data-s/");
                        sawBackup |= logical.contains("journal.backup.");
                    }
                } finally {
                    SafeFiles.deleteTree(work);
                }
            }
        }
        assertThat(sawTemp).as("data-s 임시 이름을 관찰함").isTrue();
        assertThat(sawBackup).as("백업 이름을 관찰함").isTrue();
        assertThat(checked).isGreaterThan(40);
    }

    @Test
    void 줄바꿈이_든_이름은_두_hg_모두_커밋을_거절하고_store_에_아무것도_쓰지_않는다() throws Exception {
        assumeTrue(TestHg.available());
        for (String hg : hgs()) {
            Path work = SafeFiles.newTempDir("snd");
            try {
                assertThat(TestHg.runWith(hg, work, "init", "r").rc()).isZero();
                Path repo = work.resolve("r");
                Files.writeString(repo.resolve("a\nb"), "x");
                TestHg.Out c = TestHg.runWith(hg, repo, "commit", "-A", "-m", "x");
                assertThat(c.out()).contains("'\\n' and '\\r' disallowed in filenames");
                try (var s = Files.walk(repo.resolve(".hg/store"))) {
                    assertThat(s.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).toList()).containsExactly("requires");
                }
            } finally {
                SafeFiles.deleteTree(work);
            }
        }
    }
}
