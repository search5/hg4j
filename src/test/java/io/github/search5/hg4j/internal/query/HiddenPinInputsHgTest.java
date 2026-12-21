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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.HgEnvironment;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * R3b1-38(S10 B-62, B-63): hidden 계산의 pin 입력이 비정상일 때(localtags 의 이상한 줄, 저장소에 없는 node 를 가리키는 bookmark, 두 부모가
 * 다른 dirstate) 보이는 개정이 실제 hg 7.2 와 같다. obsolete 인 맨 끝 개정 하나를 어떤 pin 이 붙잡는지만 본다.
 */
@Tag("serial")
class HiddenPinInputsHgTest {
    private static final String HG = "/usr/bin/hg";
    private Path root;
    private Path repo;
    private String n2;

    private String hg(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", "-c", "ulimit -v 4000000; exec \"$@\"", "x", HG, "--config", "experimental.evolution=all"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(false);
        pb.environment().put("HGPLAIN", "1");
        pb.environment().put("HGUSER", "t <t@x>");
        pb.environment().put("HGRCPATH", "");
        pb.environment().put("LC_ALL", "C.UTF-8");
        Process p = pb.start();
        byte[] out = p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return p.exitValue() == 0 ? new String(out, StandardCharsets.UTF_8).trim() : "ERROR";
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(Files.isExecutable(Path.of(HG))).isTrue();
        root = SafeFiles.newTempDir("pin");
        repo = root.resolve("r");
        Files.createDirectories(repo);
        hg("init");
        for (int i = 0; i < 3; i++) {
            Files.writeString(repo.resolve("f" + i), i + "\n");
            hg("add", "f" + i);
            hg("commit", "-m", "c" + i);
        }
        n2 = hg("log", "-r", "2", "-T", "{node}");
        hg("--config", "experimental.evolution.createmarkers=true", "debugobsolete", n2);
        hg("update", "-r", "0", "-q");
        assertThat(hg("log", "-T", "{rev} ")).as("pin 이 없으면 obsolete 인 개정 2 는 감춘다").isEqualTo("1 0");
    }

    @AfterEach
    void tearDown() throws Exception {
        SafeFiles.deleteTree(root);
    }

    private String ours() throws Exception {
        RepoState st = RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
        StringBuilder sb = new StringBuilder();
        List<Integer> revs = new ArrayList<>();
        for (int r : st.visibleRevs(io.github.search5.hg4j.HgScope.INCLUDING_SECRET)) {
            revs.add(r);
        }
        for (int i = revs.size() - 1; i >= 0; i--) {
            sb.append(sb.length() == 0 ? "" : " ").append(revs.get(i));
        }
        return sb.toString();
    }

    private void same(String what) throws Exception {
        assertThat(ours()).as(what).isEqualTo(hg("log", "-T", "{rev} "));
    }

    /** local tag 와 작업 사본 부모가 가리키는 obsolete 개정은 pin 되어 이름으로 풀린다(hg 와 같음). */
    @Test
    void localTagAndWorkingParentOnAHiddenChangesetResolveByName() throws Exception {
        Files.writeString(repo.resolve(".hg/localtags"), n2 + " t1\n");
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(repo)) {
            assertThat(h.resolve().setName("t1").call().toHex()).isEqualTo(hg("log", "-r", "t1", "-T", "{node}"));
        }
        Files.delete(repo.resolve(".hg/localtags"));
        hg("--hidden", "update", "-r", n2, "-q");
        try (io.github.search5.hg4j.api.Hg h = io.github.search5.hg4j.api.Hg.open(repo)) {
            assertThat(h.resolve().setName(".").call().toHex()).isEqualTo(n2).isEqualTo(hg("log", "-r", ".", "-T", "{node}"));
        }
        same("working parent");
    }

    @Test
    void localtagsLinesThatAreOddPinOnlyWhenHgPins() throws Exception {
        Path file = repo.resolve(".hg/localtags");
        String[] lines = {n2 + " t1\n", n2 + "   t1\n", n2 + " t1\r\n", n2.toUpperCase() + " t1\n", n2 + "\n", "zz t1\n",
            "1111111111111111111111111111111111111111 t1\n\n" + n2 + " t2\n", "\n\n" + n2 + " t1", n2 + " t\u00e9\n", n2 + " t1 x y\n",
            " " + n2 + " t1\n", n2 + "\tt1\n", n2.substring(0, 39) + " t1\n", n2 + " \n", n2 + " t1\n" + n2 + " t1\n"};
        for (String l : lines) {
            Files.writeString(file, l, StandardCharsets.UTF_8);
            same("localtags " + l.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t"));
        }
    }

    @Test
    void bookmarksPinOnlyTargetsInTheRepository() throws Exception {
        Path file = repo.resolve(".hg/bookmarks");
        for (String l : new String[] {n2 + " b\n", "1111111111111111111111111111111111111111 b\n",
            "0000000000000000000000000000000000000000 b\n", n2 + " b\nzz c\n"}) {
            Files.writeString(file, l);
            same("bookmarks " + l.replace("\n", "\\n"));
        }
    }

    @Test
    void dirstateParentsPinAndAnUnknownParentIsIgnored() throws Exception {
        Path file = repo.resolve(".hg/dirstate");
        byte[] d = Files.readAllBytes(file);
        byte[] node2 = java.util.HexFormat.of().parseHex(n2);
        byte[] p1 = d.clone();
        System.arraycopy(node2, 0, p1, 0, 20);
        byte[] p2 = d.clone();
        System.arraycopy(node2, 0, p2, 20, 20);
        byte[] unknown = d.clone();
        java.util.Arrays.fill(unknown, 0, 20, (byte) 0x11);
        for (var c : java.util.Map.of("p1", p1, "p2", p2, "unknown p1", unknown, "empty", new byte[0]).entrySet()) {
            Files.write(file, c.getValue());
            same("dirstate " + c.getKey());
        }
    }

    @Test
    void aTooShortDirstateIsDamagedForBothAndNeverGuessed() throws Exception {
        Path file = repo.resolve(".hg/dirstate");
        byte[] d = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(d, 30));
        assertThat(hg("log", "-T", "{rev} ")).as("hg 는 working directory state appears damaged 로 중단한다").isEqualTo("ERROR");
        // 이 라이브러리: 오류로 끝나거나(hg 와 같음) 읽지 않아야 한다. 부분 바이트를 부모로 짐작해 pin 하는 일은 없다
        try {
            assertThat(ours()).isEqualTo("1 0");
        } catch (IOException e) {
            assertThat(e).isNotNull();
        }
    }
}
