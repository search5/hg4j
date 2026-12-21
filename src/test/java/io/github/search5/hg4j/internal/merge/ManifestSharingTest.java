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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.merge.MergeModel.Ent;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.RepoState;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S13 M-8, M-2: the manifests read in one request (base, ours, theirs) share the entry objects of unchanged entries. Even with
 * many files, the number of live entry objects is the number of files plus the number of changed entries, not revisions times
 * files. The result (the content of the entries) equals what it would be without sharing.
 */
class ManifestSharingTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static FileChange put(String path, String text) {
        return new FileChange.Put(path, FileContent.of(text.getBytes(StandardCharsets.UTF_8)), null);
    }

    @Test
    void 바뀌지_않은_항목은_세_manifest_가_같은_객체를_나눠_쓴다() throws Exception {
        Path w = SafeFiles.newTempDir("msh");
        OpenOptions o = OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build());
        try {
            NodeId base;
            NodeId p1;
            NodeId p2;
            try (Hg hg = Hg.init().setDirectory(w.resolve("r")).setOptions(o).call()) {
                var c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("b").setDate(WHEN);
                for (int i = 0; i < 300; i++) {
                    c.addChange(put(String.format("d%d/f%03d", i % 7, i), "base " + i + "\n"));
                }
                base = c.call().node();
                p1 = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("p1").setDate(WHEN)
                        .addChange(put("d0/f000", "ours\n")).call().node();
                p2 = hg.commit().setParent(new ParentSpec.Node(base)).setUser(USER).setMessage("p2").setDate(WHEN)
                        .addChange(put("d1/f001", "theirs\n")).addChange(new FileChange.Put("new", FileContent.of(new byte[] {1}), null)).call().node();
            }
            var repo = OpenRepo.open(w.resolve("r"), HgEnvironment.builder().build());
            RepoState st = RepoState.of(repo);
            Files f = new Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
            TreeMap<String, Ent> mb = f.manifest(st.revlog().find(java.util.HexFormat.of().parseHex(base.toHex())));
            TreeMap<String, Ent> m1 = f.manifest(st.revlog().find(java.util.HexFormat.of().parseHex(p1.toHex())));
            TreeMap<String, Ent> m2 = f.manifest(st.revlog().find(java.util.HexFormat.of().parseHex(p2.toHex())));
            assertThat(mb).hasSize(300);
            assertThat(m1).hasSize(300);
            assertThat(m2).hasSize(301);
            Set<Ent> distinct = Collections.newSetFromMap(new IdentityHashMap<>());
            distinct.addAll(mb.values());
            distinct.addAll(m1.values());
            distinct.addAll(m2.values());
            // 300 in the base + 1 changed by ours + 1 changed by theirs + 1 added by theirs
            assertThat(distinct).hasSize(303);
            assertThat(m1.get("d0/f000").node()).isNotEqualTo(mb.get("d0/f000").node());
            assertThat(m1.get("d3/f003")).isSameAs(mb.get("d3/f003"));
            assertThat(m2.get("d3/f003")).isSameAs(mb.get("d3/f003"));
            assertThat(m2.get("d1/f001").node()).isNotEqualTo(mb.get("d1/f001").node());
            // the entry content equals that of an unshared manifest: compare with what a fresh Files reads for the first time
            Files fresh = new Files(st, LfsObjectAccess.local(repo.lfsObjectsDir()));
            assertThat(fresh.manifest(st.revlog().find(java.util.HexFormat.of().parseHex(p2.toHex())))).isEqualTo(m2);
        } finally {
            SafeFiles.deleteTree(w);
        }
    }
}
