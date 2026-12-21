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
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 읽기 규칙 후보 R3b1-27(S05 10a, G-14): {@code clone-bundles.url-template} 값의 모양(자리표시자 없음, 둘, 모르는 이름, 빈
 * 중괄호, 짝이 안 맞는 중괄호, 상대 경로, 쿼리, 퍼센트, 다른 scheme). 실제 hg 7.2({@code hg admin::clone-bundles-refresh},
 * 올리기와 지우기 명령은 아무것도 하지 않는 {@code true})와 이 라이브러리({@code cloneBundles()}, 아무것도 하지 않는 게시 콜백)에 같은 값을
 * 주어 점검이 받아들여졌는지와 목록에 적힌 줄(bundle 파일 이름을 자리표시로 바꿔)을 견준다.
 */
class CloneBundleUrlTemplateShapesHgTest {
    private record Obs(boolean ok, String manifest) {}

    private static final java.util.Set<String> STRICTER = java.util.Set.of("format-width", "format-precision", "conversion-s",
            "conversion-r", "attribute", "index");

    private static String normalize(String manifest) {
        return manifest.replaceAll("full-gzip-v2-(\\d+)_revs-[0-9a-f]+_tip-[^ .]*\\.hg", "<B:$1>");
    }

    private static Path make(Path dir, String name, String template, boolean realHg) throws Exception {
        Path r = dir.resolve(name);
        assertThat(TestHg.run(dir, "init", r.toString()).rc()).isZero();
        String extra = realHg ? "upload-command=true\ndelete-command=true\n" : "";
        Files.writeString(r.resolve(".hg/hgrc"),
                "[extensions]\nclonebundles=\n[clone-bundles]\nauto-generate.formats=gzip-v2\nurl-template=" + template + "\n" + extra);
        for (int i = 0; i < 3; i++) {
            Files.writeString(r.resolve("a" + i), "x\n");
            assertThat(TestHg.run(r, "add", "a" + i).rc()).isZero();
            assertThat(TestHg.run(r, "commit", "-m", "a" + i).rc()).isZero();
        }
        return r;
    }

    private static String manifest(Path r) throws Exception {
        Path m = r.resolve(".hg/clonebundles.manifest");
        return Files.isRegularFile(m) ? normalize(Files.readString(m, StandardCharsets.ISO_8859_1)) : "-";
    }

    @Test
    void urlTemplateShapesBehaveLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("cburl-");
        try {
            Map<String, String> c = new LinkedHashMap<>();
            c.put("plain", "https://cdn.example/{basename}");
            c.put("only-basename", "{basename}");
            c.put("no-placeholder", "https://cdn.example/fixed.hg");
            c.put("two-placeholders", "https://cdn.example/{basename}/{basename}");
            c.put("unknown-name", "https://cdn.example/{other}");
            c.put("empty-braces", "https://cdn.example/{}/{basename}");
            c.put("double-braces", "https://cdn.example/{{basename}}");
            c.put("open-brace", "https://cdn.example/{basename");
            c.put("close-brace", "https://cdn.example/basename}");
            c.put("upper-name", "https://cdn.example/{BASENAME}");
            c.put("spaced-name", "https://cdn.example/{ basename }");
            c.put("relative", "relative/{basename}");
            c.put("query", "https://cdn.example/{basename}?a=1");
            c.put("percent", "https://cdn.example/%20{basename}");
            c.put("file-scheme", "file:///x/{basename}");
            c.put("ftp-scheme", "ftp://cdn.example/{basename}");
            c.put("trailing-space", "https://cdn.example/{basename} ");
            c.put("with-format-spec", "https://cdn.example/{basename:s}");
            c.put("format-width", "https://cdn.example/{basename:>10}");
            c.put("format-precision", "https://cdn.example/{basename:.3}");
            c.put("format-number", "https://cdn.example/{basename:d}");
            c.put("format-empty", "https://cdn.example/{basename:}");
            c.put("conversion-s", "https://cdn.example/{basename!s}");
            c.put("conversion-r", "https://cdn.example/{basename!r}");
            c.put("positional", "https://cdn.example/{0}");
            c.put("attribute", "https://cdn.example/{basename.upper}");
            c.put("index", "https://cdn.example/{basename[0]}");
            StringBuilder diffs = new StringBuilder();
            for (Map.Entry<String, String> e : c.entrySet()) {
                Path hr = make(dir, "h-" + e.getKey(), e.getValue(), true);
                boolean hok = TestHg.run(hr, "admin::clone-bundles-refresh").rc() == 0;
                Obs h = new Obs(hok, manifest(hr));
                Path or = make(dir, "o-" + e.getKey(), e.getValue(), false);
                boolean ok = true;
                var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> { }, b -> { })).build();
                try (Hg g = Hg.open(or, OpenOptions.defaults().environment(env))) {
                    g.cloneBundles().call();
                } catch (Throwable t) {
                    ok = false;
                }
                Obs o = new Obs(ok, manifest(or));
                System.err.println(e.getKey() + " hg=" + h + " ours=" + o);
                if (STRICTER.contains(e.getKey())) {
                    // S05 10a: hg 는 받지만 서버는 거절하는 서식 지정. 거절하고 목록을 만들지 않는다
                    assertThat(h.ok()).as(e.getKey() + " hg").isTrue();
                    assertThat(o).as(e.getKey()).isEqualTo(new Obs(false, "-"));
                } else if (!h.equals(o)) {
                    diffs.append(e.getKey()).append(" hg=").append(h).append(" ours=").append(o).append('\n');
                }
            }
            assertThat(diffs.toString()).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /**
     * 빈 {@code url-template} 값: 실제 hg 7.2 의 {@code hg admin::clone-bundles-refresh} 는 목록 줄을 다시 읽다가 예외로 끝나(종료 코드 0 아님)
     * 목록 파일을 남기지 않는다. 이 라이브러리도 같은 결과여야 하므로, 콜백으로 게시할 때 빈 값은 값이 없는 경우와 같게 USAGE 로 거절하고
     * 번들을 만들기 전에 끝나 목록 파일을 남기지 않는다.
     */
    @Test
    void anEmptyUrlTemplateIsRefusedLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("cburl-empty-");
        try {
            Path hr = make(dir, "h-empty", "", true);
            assertThat(TestHg.run(hr, "admin::clone-bundles-refresh").rc()).as("hg 는 빈 값에서 끝내 실패한다").isNotZero();
            assertThat(manifest(hr)).as("hg 는 목록을 남기지 않는다").isEqualTo("-");
            Path or = make(dir, "o-empty", "", false);
            var env = HgEnvironment.builder().cloneBundlePublisher(CloneBundlePublisher.of(b -> { }, b -> { })).build();
            try (Hg g = Hg.open(or, OpenOptions.defaults().environment(env))) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> g.cloneBundles().call())
                        .isInstanceOf(io.github.search5.hg4j.errors.HgException.class)
                        .satisfies(e -> assertThat(((io.github.search5.hg4j.errors.HgException) e).kind())
                                .isEqualTo(io.github.search5.hg4j.errors.HgErrorKind.USAGE))
                        .hasMessageContaining("url-template");
            }
            assertThat(manifest(or)).as("이 라이브러리도 목록을 남기지 않는다").isEqualTo("-");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
