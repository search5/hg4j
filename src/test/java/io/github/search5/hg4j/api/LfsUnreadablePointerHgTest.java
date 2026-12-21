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

import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.lfs.LfsMode;
import io.github.search5.hg4j.model.LfsFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * 개정 표시 0x2000 이 붙었는데 저장 글이 읽을 수 없는 포인터인 파일이 하나라도 있으면 LFS 파일 목록
 * 전체가 실패하는가. 실제 hg(표준판 7.2 와 Rust 7.2.4)의 {@code files -r 0 "set:lfs()"} 가 같은 저장소에서 abort 하는지(좋은 LFS
 * 파일이 같이 있어도 목록 전체가 abort, 글에 경로와 12자 node 가 있음)와 대조한다. 포인터 모양을 여러 가지로 바꿔 hg 가 받는 모양은
 * 우리도 받고 hg 가 거절하는 모양은 우리도 거절해야 한다.
 */
@Tag("serial")
class LfsUnreadablePointerHgTest {
    private static final String OID = "6d2c88734328f8fc16beefe244e39a4d3d91d17d6eaa859b8d390b18859790a3";
    private static final String HEAD = "version https://git-lfs.github.com/spec/v1\n";

    private static Map<String, String> variants() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("not-a-pointer", "plain small\n");
        v.put("bad-oid-chars", HEAD + "oid sha256:" + "zz".repeat(32) + "\nsize 5\n");
        v.put("short-oid", HEAD + "oid sha256:abcd\nsize 5\n");
        v.put("upper-oid", HEAD + "oid sha256:" + OID.toUpperCase(java.util.Locale.ROOT) + "\nsize 5\n");
        v.put("size-not-number", HEAD + "oid sha256:" + OID + "\nsize x\n");
        v.put("size-negative", HEAD + "oid sha256:" + OID + "\nsize -5\n");
        v.put("missing-size", HEAD + "oid sha256:" + OID + "\n");
        v.put("missing-oid", HEAD + "size 5\n");
        v.put("wrong-version", "version http://example.org/v1\noid sha256:" + OID + "\nsize 5\n");
        v.put("no-version", "oid sha256:" + OID + "\nsize 5\n");
        v.put("oid-other-hash", HEAD + "oid md5:" + OID + "\nsize 5\n");
        v.put("extra-key-ok", HEAD + "oid sha256:" + OID + "\nsize 5\nx-extra value\n");
        v.put("valid-ok", HEAD + "oid sha256:" + OID + "\nsize 5\n");
        v.put("unsorted-keys", HEAD + "size 5\noid sha256:" + OID + "\n");
        v.put("no-final-newline", HEAD + "oid sha256:" + OID + "\nsize 5");
        v.put("crlf", HEAD.replace("\n", "\r\n") + "oid sha256:" + OID + "\r\nsize 5\r\n");
        v.put("duplicate-oid", HEAD + "oid sha256:" + OID + "\noid sha256:" + OID + "\nsize 5\n");
        v.put("empty", "");
        return v;
    }

    @Test
    void oneUnreadablePointerFailsTheWholeListLikeRealHg() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path dir = SafeFiles.newTempDir("lfsbadptr-");
        try {
            String[] hgs = TestHg.rustAvailable() ? new String[] {"/usr/bin/hg", TestHg.RUST} : new String[] {"/usr/bin/hg"};
            List<String> bad = new ArrayList<>();
            int n = 0;
            for (Map.Entry<String, String> e : variants().entrySet()) {
                n++;
                Path repo = dir.resolve("r" + n);
                assertThat(TestHg.run(dir, "init", repo.toString(), "--config", "format.use-persistent-nodemap=false").rc()).isZero();
                Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nlfs=\n[lfs]\nthreshold=1000\nusercache=" + dir.resolve("uc") + "\nurl=null://\n");
                Files.writeString(repo.resolve("a"), "hello ".repeat(200) + "\n");
                Files.writeString(repo.resolve("b"), e.getValue(), StandardCharsets.ISO_8859_1);
                Files.writeString(repo.resolve("c"), "cc\n");
                assertThat(TestHg.run(repo, "commit", "-Aqm", "one", "-d", "1 0").rc()).isZero();
                // 둘째 파일의 저장 글을 바꾸지 않고 개정 표시 0x2000 만 켠다(인라인 색인 첫 항목의 6, 7번째 바이트)
                Path index = repo.resolve(".hg/store/data/b.i");
                byte[] raw = Files.readAllBytes(index);
                assertThat(raw[6] & 0xff).as("표시가 아직 꺼져 있다").isZero();
                raw[6] = 0x20;
                Files.write(index, raw);
                String node12 = TestHg.run(repo, "log", "-r", "0", "-T", "{node|short}").out().trim();

                String ours;
                try (Hg hg = Hg.open(repo)) {
                    try {
                        List<LfsFile> files = hg.lfsFiles().setRevision(new RevisionSelector.Rev(0)).setMode(LfsMode.ALL).call();
                        ours = "받음 " + files.size();
                    } catch (HgRepositoryException ex) {
                        assertThat(ex.kind()).as(e.getKey()).isEqualTo(HgErrorKind.CORRUPT);
                        ours = "거절 " + ex.getMessage();
                        assertThat(ex.getMessage()).as(e.getKey() + " 글에 경로").contains("b");
                    }
                }
                StringBuilder line = new StringBuilder(String.format("%-18s 우리 %s", e.getKey(), ours.replace('\n', ' ')));
                for (String hg : hgs) {
                    TestHg.Out o = TestHg.runWith(hg, repo, "files", "-r", "0", "set:lfs()");
                    boolean hgAborts = o.rc() != 0;
                    String first = o.out().trim().replace('\n', ' ');
                    line.append(" | ").append(hg.contains("rust") ? "Rust " : "표준 ").append(hgAborts ? first : "받음 " + first);
                    if (hgAborts) {
                        assertThat(first).as(e.getKey() + " hg 글에 경로와 node").contains("b@" + node12);
                    }
                    if (hgAborts != ours.startsWith("거절")) {
                        bad.add(e.getKey() + ": hg(" + hg + ") " + (hgAborts ? "abort" : "받음") + ", 우리 " + ours);
                    } else if (hgAborts) {
                        assertThat(ours).as(e.getKey() + " 우리 글에 12자 node").contains(node12);
                    }
                }
                System.out.println("LFS 포인터 " + line);
            }
            bad.forEach(System.out::println);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
