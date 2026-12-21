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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.HgRecording;
import vectors.Json;
import vectors.SafeFiles;

/**
 * bundlespec 의 비정상 모양(S04 8.1, 읽기 규칙 빈틈 R3-17, V08)을 실제 hg 의 {@code hg bundle -t} 와 견준다. hg 가 받은 글은 같은
 * 파트 종류와 changegroup 판으로 받고, hg 가 거절하거나 비정상 종료한 글은 깨끗이 거절한다(D-1).
 *
 * <p>정답 녹화: 평소에는 {@code src/test/resources/hg-recordings/bundlespec.jsonl.xz} 의 녹화(hg 가 만든 저장소 사진과 spec 마다 hg 의 수락 여부와 파트
 * 종류)를 재생한다. 모드와 키는 {@link HgRecording}({@code HG4J_HG_LIVE=1} 재녹화, {@code HG4J_HG_CHECK=1} 실제 hg 와 확인).
 */
class BundleSpecHgDifferentialTest {
    private static final String[] SPECS = {
        "none-v2;phases=maybe", "none-v2;phases=true", "none-v2;phases=1", "none-v2;phases=yes", "none-v2;phases=on",
        "none-v2;phases=always", "none-v2;phases=false", "none-v2;phases=0", "none-v2;phases=no", "none-v2;phases=off",
        "none-v2;phases=never", "none-v2;phases=TRUE", "none-v2;;x", "none-v2;x", "none-v2;x=1", "none-v2;cg.version=abc",
        "none-v2;cg.version=%30%33", "none-v2;cg.version=02;cg.version=03", "none-v2;cg.version=03;cg.version=02",
        "none-v2;phases=true;phases=false", "none-v2;phases=false;phases=true", "none-v2; phases=true",
        "none-v2;phases= true", "none-v2;phases=%74rue", "none-v2;phases=%zz", "none-v2;phases=", "none-v2;=1",
        "none-v2;revbranchcache=FALSE", "none-v2;revbranchcache=no", "none-v2;tagsfnodescache=0", "none-v2;changegroup=no",
        "none-v2;changegroup=maybe", "none-v2;changegroup=", "none-v2;changegroup=false;phases=1", "--v2", "none-", "-v2",
        "none-v2-v3", "none-v2;", ";", "none-v2;;", "none--v2", "none-v3;cg.version=02", "none-v2;obsolescence=maybe",
        // E-82: stream= 값과 v1 의 cg.version
        "none-v2;stream=V2", "none-v2;stream=", "none-v2;stream=v1", "none-v2;stream=v3", "none-v1;cg.version=02",
        "none-v1;cg.version=01", "none-v1;cg.version=03", "none-v2;stream=v2;cg.version=02", "none-v1;stream=v2",
    };

    private static List<String> kinds(byte[] file) throws Exception {
        List<String> out = new ArrayList<>();
        if (file.length >= 4 && file[0] == 'H' && file[1] == 'G' && file[2] == '1' && file[3] == '0') {
            return List.of("bundle1"); // 판 1 bundle 은 파트가 없다
        }
        BundleReader r = BundleReader.open(new java.io.ByteArrayInputStream(file), ExchangeLimits.defaults()).raw();
        for (Part p = r.nextPart(); p != null; p = r.nextPart()) {
            p.payloadBytes();
            String v = p.param("version") == null ? "" : "/" + new String(p.param("version"));
            out.add(p.kind() + v);
        }
        return out;
    }

    private static final String BUILD = "hg init; hg debugbuilddag -m -o -n '+6 :a +3 <a +2 /a +1'";

    /** hg 로 임시 저장소를 만들어 돌려준다(녹화로 재생하는 평소 실행에서는 만들지 않는다). */
    private static Path buildRepoLive() throws Exception {
        Path repo = SafeFiles.newTempDir("s04-spec");
        assertThat(TestHg.run(repo, "init", repo.toString()).rc()).isZero();
        assertThat(TestHg.run(repo, "-R", repo.toString(), "debugbuilddag", "-m", "-o", "-n", "+6 :a +3 <a +2 /a +1").rc()).isZero();
        return repo;
    }

    private static List<String> nodesOf(Path repo) throws Exception {
        List<String> nodes = new ArrayList<>();
        for (String l : TestHg.run(repo, "-R", repo.toString(), "log", "-T", "{node}\n").out().split("\n")) {
            if (l.length() == 40) {
                nodes.add(0, l);
            }
        }
        return nodes;
    }

    @Test
    void bundlespecShapesMatchRealHg() throws Exception {
        HgRecording rec = HgRecording.open("bundlespec", "/usr/bin/hg");
        Assumptions.assumeTrue(rec.hgAvailable() || rec.hasRecordings(), "hg 도 녹화도 없음");
        Path work = SafeFiles.newTempDir("s04-spec-out");
        Path[] live = new Path[1]; // 실제 hg 로 돌아야 하는 장면이 있을 때만 만드는 저장소
        Path repo = SafeFiles.newTempDir("s04-spec-repo");
        try {
            Map<String, Object> repoData = rec.obtain("repo", BUILD + "; hg log -T '{node}\\n'", () -> {
                live[0] = buildRepoLive();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("repo", HgRecording.snapshotRepo(live[0]));
                m.put("nodes", new ArrayList<Object>(nodesOf(live[0])));
                return m;
            });
            HgRecording.restoreRepo(Json.map(repoData.get("repo")), repo);
            List<byte[]> nodes = new ArrayList<>();
            for (Object n : Json.list(repoData.get("nodes"))) {
                nodes.add(Hex.decode(Json.str(n)));
            }
            List<String> bad = new ArrayList<>();
            int i = 0;
            for (String spec : SPECS) {
                i++;
                int num = i;
                Map<String, Object> hgSide = rec.obtain("spec:" + spec, BUILD + "; hg bundle -q -a -t '" + spec + "' out; parts of out (kind/version)", () -> {
                    if (live[0] == null) {
                        live[0] = buildRepoLive();
                    }
                    Path hgOut = work.resolve("hg-" + num);
                    TestHg.Out o = TestHg.run(live[0], "-R", live[0].toString(), "bundle", "-q", "-a", "-t", spec, hgOut.toString());
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("accepts", o.rc() == 0);
                    if (o.rc() == 0) {
                        m.put("kinds", new ArrayList<Object>(kinds(Files.readAllBytes(hgOut))));
                    }
                    return m;
                });
                boolean hgAccepts = (Boolean) hgSide.get("accepts");
                Path mine = work.resolve("mine-" + i);
                boolean accepts;
                String err = "";
                try {
                    BundleMaker.make(RepoLayout.open(repo), spec, nodes, node -> 1, mine);
                    accepts = true;
                } catch (BundleSpecException | IllegalArgumentException e) {
                    accepts = false;
                    err = e.getMessage();
                }
                if (hgAccepts != accepts) {
                    bad.add("[" + spec + "] hg " + (hgAccepts ? "받음" : "거절") + ", 우리 " + (accepts ? "받음" : "거절 " + err));
                } else if (accepts) {
                    List<String> hgKinds = Json.list(hgSide.get("kinds")).stream().map(Json::str).toList();
                    List<String> ourKinds = kinds(Files.readAllBytes(mine));
                    if (!ourKinds.equals(hgKinds)) {
                        bad.add("[" + spec + "] 파트 ours=" + ourKinds + " hg=" + hgKinds);
                    }
                }
            }
            rec.flush(true);
            System.out.println(rec.summary());
            rec.notices().forEach(System.out::println);
            bad.forEach(System.out::println);
            assertThat(bad).isEmpty();
            assertThat(rec.mismatches()).as("녹화와 실제 hg 가 다른 spec").isEmpty();
        } finally {
            if (live[0] != null) {
                SafeFiles.deleteTree(live[0]);
            }
            SafeFiles.deleteTree(repo);
            SafeFiles.deleteTree(work);
        }
    }
}
