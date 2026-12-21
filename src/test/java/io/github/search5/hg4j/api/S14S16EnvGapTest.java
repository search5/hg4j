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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Gap-filling tests for S14/S01 F-40 and F-42 (the manifest of a commit without files), S16 E-3 and E-10 (environment variables are not read),
 * and S16 C-2 (dangerous paths are rejected).
 */
class S14S16EnvGapTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options(Map<String, String> env) {
        Map<String, String> all = new HashMap<>(env);
        all.put("HGRCPATH", "");
        all.put("PATH", "/usr/bin:/bin");
        return OpenOptions.defaults().environment(HgEnvironment.builder().environmentVariables(all).build());
    }

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    private static String manifestOf(Path repo, int rev) throws Exception {
        Revlog cl = Revlog.open(repo.resolve(".hg/store/00changelog.i"), repo.resolve(".hg/store/00changelog.d"));
        return ChangesetCodec.parse(cl.rawText(rev)).manifest();
    }

    @Test
    void S01_F_40_F_42_파일_없는_첫_커밋은_manifest_0_40자이고_바뀐_파일_없는_커밋은_부모_manifest_를_가리킨다() throws Exception {
        Path w = SafeFiles.newTempDir("f40");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options(Map.of())).call().close();
            try (Hg hg = Hg.open(repo, options(Map.of()))) {
                NodeId root = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("empty").setDate(WHEN).setAllowEmpty(true).call().node();
                assertThat(manifestOf(repo, 0)).as("F-40 처음부터 파일이 없으면 0 40자").isEqualTo("0".repeat(40));
                assertThat(Files.exists(repo.resolve(".hg/store/00manifest.i")) ? Files.size(repo.resolve(".hg/store/00manifest.i")) : 0)
                        .as("manifest 개정을 만들지 않는다").isZero();
                NodeId a = hg.commit().setParent(new ParentSpec.Node(root)).setUser(USER).setMessage("a").setDate(WHEN)
                        .addChange(put("a", "a\n")).call().node();
                String m1 = manifestOf(repo, 1);
                assertThat(m1).isNotEqualTo("0".repeat(40));
                // F-42: a commit with no changed files (allow-empty) reuses the parent's manifest node without creating a manifest revision
                hg.commit().setParent(new ParentSpec.Node(a)).setUser(USER).setMessage("same").setDate(WHEN).setAllowEmpty(true).call();
                assertThat(manifestOf(repo, 2)).isEqualTo(m1);
                // F-40: deleting every file while a parent exists yields a real empty-manifest revision (not the all-zero node)
                NodeId c = hg.tip().call();
                hg.commit().setParent(new ParentSpec.Node(c)).setUser(USER).setMessage("rm").setDate(WHEN)
                        .addChange(new FileChange.Delete(io.github.search5.hg4j.RepoPath.of("a"))).call();
                String empty = manifestOf(repo, 3);
                assertThat(empty).isNotEqualTo("0".repeat(40)).isNotEqualTo(m1);
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S16_E_3_E_10_인코딩과_사용자와_병합_환경_변수는_저장_결과에_영향이_없다() throws Exception {
        Path w = SafeFiles.newTempDir("e3");
        try {
            Map<String, String> noisy = new HashMap<>();
            for (String kv : new String[] {"HGENCODING=ascii", "HGENCODINGMODE=strict", "HGENCODINGAMBIGUOUS=wide", "LANG=C", "LC_ALL=C", "HGPLAIN=1",
                "HGPLAINEXCEPT=i18n", "HGEDITOR=/bin/false", "VISUAL=/bin/false", "EDITOR=/bin/false", "HGMERGE=/bin/false", "HGUSER=someone else <x@y>",
                "EMAIL=z@z", "LOGNAME=zz", "HGZSTDPOLICY=cext-only"}) {
                noisy.put(kv.substring(0, kv.indexOf('=')), kv.substring(kv.indexOf('=') + 1));
            }
            String[] nodes = new String[2];
            for (int i = 0; i < 2; i++) {
                Path repo = w.resolve("r" + i);
                Map<String, String> env = i == 0 ? Map.of() : noisy;
                Hg.init().setDirectory(repo).setOptions(options(env)).call().close();
                try (Hg hg = Hg.open(repo, options(env))) {
                    nodes[i] = hg.commit().setParent(new ParentSpec.Root()).setUser(new HgUser("한글 <h@x>")).setMessage("설명 café")
                            .setDate(WHEN).addChange(put("한글/파일.txt", "내용\n")).call().node().toHex();
                    assertThat(hg.log().setStart(NodeId.fromHex(nodes[i])).call().iterator().next().description()).isEqualTo("설명 café");
                }
            }
            assertThat(nodes[1]).as("환경 변수가 달라도 같은 changeset node").isEqualTo(nodes[0]);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }

    @Test
    void S16_C_2_위험한_경로는_거절하고_저장소는_그대로이다() throws Exception {
        Path w = SafeFiles.newTempDir("c2");
        try {
            Path repo = w.resolve("r");
            Hg.init().setDirectory(repo).setOptions(options(Map.of())).call().close();
            try (Hg hg = Hg.open(repo, options(Map.of()))) {
                NodeId base = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("b").setDate(WHEN).addChange(put("a", "a\n")).call().node();
                for (String bad : new String[] {"a/.hg/x", ".hg/x", "a//b", "../x", "/x", "a/", "a/./b"}) {
                    var c = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("m").setDate(WHEN).addChange(put(bad, "x\n"));
                    assertThatThrownBy(c::call).as(bad).isInstanceOf(HgException.class);
                    assertThat(hg.tip().call()).as("거절 뒤 저장소 불변 " + bad).isEqualTo(base);
                }
            }
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
