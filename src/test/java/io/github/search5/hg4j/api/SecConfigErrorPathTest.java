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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * SEC (S03 C-12): the public message of a {@code CONFIG} exception raised while reading configuration never contains a server directory, even
 * when the repository path contains text that resembles a message separator such as {@code ": "}. Passwords on the offending line are masked as well.
 */
class SecConfigErrorPathTest {
    private interface Setup {
        void apply(Path repo) throws Exception;
    }

    private static void hgrc(Path repo, String text) throws Exception {
        Files.writeString(repo.resolve(".hg/hgrc"), text);
    }

    private static Map<String, Setup> setups() {
        Map<String, Setup> m = new LinkedHashMap<>();
        m.put("syntax", r -> hgrc(r, "[a[b]\n"));
        m.put("leading-space", r -> hgrc(r, "  x = 1\n"));
        m.put("long-line", r -> hgrc(r, "[a]\nb = " + "x".repeat(2 << 20) + "\n"));
        m.put("long-value", r -> hgrc(r, "[a]\nb = 1\n" + ("  " + "x".repeat(60_000) + "\n").repeat(40)));
        m.put("big-file", r -> hgrc(r, "# c\n".repeat(5 << 20)));
        m.put("cycle", r -> hgrc(r, "%include hgrc\n"));
        m.put("cycle-two", r -> {
            hgrc(r, "%include other.rc\n");
            Files.writeString(r.resolve(".hg/other.rc"), "%include " + r.resolve(".hg/hgrc") + "\n");
        });
        m.put("deep", r -> {
            hgrc(r, "%include i0\n");
            for (int i = 0; i < 80; i++) {
                Files.writeString(r.resolve(".hg/i" + i), "%include i" + (i + 1) + "\n");
            }
            Files.writeString(r.resolve(".hg/i80"), "[a]\nb=1\n");
        });
        m.put("many", r -> {
            hgrc(r, "%include one\n".repeat(5000));
            Files.writeString(r.resolve(".hg/one"), "[a]\nb=1\n");
        });
        m.put("include-dir", r -> hgrc(r, "%include " + r.resolve(".hg/store") + "\n"));
        m.put("include-closed", r -> {
            Path f = Files.writeString(r.resolve(".hg/closed.rc"), "[a]\n");
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("---------"));
            hgrc(r, "%include closed.rc\n");
        });
        m.put("include-through-file", r -> hgrc(r, "%include hgrc/x\n"));
        m.put("include-broken", r -> {
            hgrc(r, "%include broken.rc\n");
            Files.writeString(r.resolve(".hg/broken.rc"), "[a[b]\n");
        });
        m.put("include-through-file-abs", r -> hgrc(r, "%include " + r.resolve(".hg/hgrc/x") + "\n"));
        return m;
    }

    @Test
    void 오류_줄의_비밀번호는_공개_글에서_가린다() throws Exception {
        Path work = SafeFiles.newTempDir("secline-");
        try {
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            int i = 0;
            for (String line : new String[] {"  x.password = s3cretPW", "x.password s3cretPW", "[http_proxy]\n  passwd=s3cretPW",
                "  default = http://u:s3cretPW@h/r", "http://u:s3cretPW@h/r", " key.PassPhrase : s3cretPW"}) {
                Path repo = work.resolve("r" + i++);
                Hg.init().setDirectory(repo).setOptions(options).call().close();
                hgrc(repo, line.replace("\\n", "\n") + "\n");
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> Hg.open(repo, options))
                        .isInstanceOf(HgException.class).hasMessageStartingWith("config error at hgrc:")
                        .satisfies(e -> assertThat(e.getMessage()).contains("***").doesNotContain("s3cretPW"));
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void 설정_오류의_공개_글에는_서버_폴더가_없다() throws Exception {
        List<String> leaks = new ArrayList<>();
        List<String> raised = new ArrayList<>();
        Path work = SafeFiles.newTempDir("seccfg-");
        try {
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
            int i = 0;
            for (String dirName : new String[] {"plain", "colon: space", "colon:7: n"}) {
                for (Map.Entry<String, Setup> s : setups().entrySet()) {
                    Path repo = work.resolve(dirName).resolve("zzsecret" + i++).resolve("r");
                    Files.createDirectories(repo.getParent());
                    Hg.init().setDirectory(repo).setOptions(options).call().close();
                    s.getValue().apply(repo);
                    try (Hg hg = Hg.open(repo, options)) {
                        hg.tags().call();
                    } catch (HgException e) {
                        raised.add(s.getKey());
                        if (e.getMessage().contains("zzsecret") || e.getMessage().contains(work.toString())) {
                            leaks.add(dirName + " " + s.getKey() + ": " + e.getMessage().substring(0, Math.min(300, e.getMessage().length())));
                        }
                    }
                    Hg.inspect(repo, options.environment());
                }
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
        assertThat(leaks).isEmpty();
        assertThat(raised).contains("syntax", "cycle", "cycle-two", "include-dir", "include-broken");
    }
}
