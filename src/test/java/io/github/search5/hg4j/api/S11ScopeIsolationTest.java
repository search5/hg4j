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

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.model.Changeset;
import io.github.search5.hg4j.model.TreeEntry;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/**
 * S11 V-1, V-6(읽기 보강 R3b3-23, 위험도 상): 같은 저장소를 기본 범위와 secret 포함 범위로 번갈아, 그리고 동시에 질의해도 두 범위는 서로 영향이
 * 없다. 기준은 secret 포함 범위를 한 번도 쓰지 않고 새로 연 핸들의 기본 범위 결과이다(정답 장면은 범위마다 새 저장소를 열어 캐시가 범위 사이에
 * 새는 것을 잡지 못한다).
 */
class S11ScopeIsolationTest {
    private static final String[] REPOS = {"basic", "rand2", "rand3", "rand4"};

    /** 한 핸들의 읽기 결과를 한 글로 모은다: tip, tags, bookmarks, branches, 번호와 접두 해석, 이름 해석, manifest, 폴더 트리, 조상 목록. */
    private static String snapshot(Hg h, List<String> probes) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("tip=").append(h.tip().call().toHex()).append('\n');
        sb.append("tags=").append(h.tags().call()).append('\n');
        sb.append("bookmarks=").append(h.bookmarks().call()).append('\n');
        sb.append("branches=").append(h.branches().setIncludeClosed(true).call()).append('\n');
        sb.append("branches-open=").append(h.branches().call()).append('\n');
        List<String> names = new ArrayList<>(probes);
        for (int i = -3; i < 40; i++) {
            names.add(Integer.toString(i));
        }
        names.add("tip");
        names.add(".");
        int k = 0;
        for (String p : names) {
            sb.append("resolve#").append(k++).append('=');
            try {
                sb.append(h.resolve().setName(p).call().toHex());
            } catch (HgException e) {
                sb.append("ERR ").append(e.kind());
            }
            sb.append('\n');
        }
        for (String p : probes) {
            sb.append("prefix#").append(k++).append('=');
            try {
                sb.append(h.resolve().setHexPrefixOnly(p).call().toHex());
            } catch (HgException e) {
                sb.append("ERR ").append(e.kind());
            }
            sb.append('\n');
        }
        NodeId tip = h.tip().call();
        if (!tip.toHex().matches("0+")) {
            sb.append("manifest=");
            try (HgCursor<?> c = h.manifest().setRevision(tip).call()) {
                for (Object e : c) {
                    sb.append(e).append(';');
                }
            }
            sb.append("\ntree=");
            try (HgCursor<TreeEntry> c = h.tree().setRevision(tip).setUnlimitedDepth().call()) {
                for (TreeEntry e : c) {
                    sb.append(e).append(';');
                }
            }
            sb.append("\nancestors=");
            try (HgCursor<Changeset> c = h.range().setInclude(tip).call()) {
                for (Changeset cs : c) {
                    sb.append(cs.node().toHex()).append(',');
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static List<String> secretNodes(Hg secret, Hg visible) throws Exception {
        TreeSet<String> out = new TreeSet<>();
        for (int i = 0; i < 60; i++) {
            try {
                String hex = secret.resolve().setName(Integer.toString(i)).call().toHex();
                try {
                    visible.resolve().setName(hex).call();
                } catch (HgException e) {
                    out.add(hex);
                }
            } catch (HgException e) {
                break;
            }
        }
        return new ArrayList<>(out);
    }

    @Test
    void interleavedAndConcurrentScopesDoNotLeak() throws Exception {
        Path master = Vectors.bundle("S11", "repos.tar.xz").master();
        int withSecret = 0;
        for (String name : REPOS) {
            Path repo = master.resolve(name);
            List<String> secrets;
            String reference;
            List<String> probes = new ArrayList<>();
            // 기준: secret 포함 범위를 한 번도 쓰지 않은 새 핸들의 기본 범위
            try (Hg cold = Hg.open(repo); Hg probe = Hg.open(repo)) {
                secrets = secretNodes(probe.includingSecret(), cold);
                for (String s : secrets) {
                    probes.add(s);
                    probes.add(s.substring(0, 8));
                    probes.add(s.substring(0, 12));
                }
                reference = snapshot(Hg.open(repo), probes);
            }
            if (secrets.isEmpty()) {
                continue;
            }
            withSecret++;
            for (String s : secrets) {
                assertThat(reference).as("%s: 기준 결과에 secret node 가 없음", name).doesNotContain(s);
            }
            try (Hg h = Hg.open(repo)) {
                Hg secretScope = h.includingSecret();
                String secretView = snapshot(secretScope, probes);
                assertThat(secretView).as("%s: secret 포함 범위는 secret 을 보임", name).contains(secrets.get(0));
                // 번갈아(같은 핸들의 두 범위)
                for (int i = 0; i < 8; i++) {
                    assertThat(snapshot(secretScope, probes)).as("%s: secret 범위 %d번째", name, i).isEqualTo(secretView);
                    assertThat(snapshot(h, probes)).as("%s: 기본 범위 %d번째", name, i).isEqualTo(reference);
                }
                // 다른 핸들(같은 저장소를 따로 연 것)의 기본 범위
                try (Hg other = Hg.open(repo)) {
                    assertThat(snapshot(other, probes)).as("%s: 다른 핸들", name).isEqualTo(reference);
                    assertThat(snapshot(other.includingSecret(), probes)).isEqualTo(secretView);
                    assertThat(snapshot(other, probes)).as("%s: 다른 핸들, secret 범위 뒤", name).isEqualTo(reference);
                }
                // 한 스레드가 두 범위를 번갈아, 다른 스레드가 기본 범위만
                AtomicReference<Throwable> failure = new AtomicReference<>();
                Runnable inter = () -> {
                    try {
                        for (int i = 0; i < 25; i++) {
                            assertThat(snapshot(secretScope, probes)).isEqualTo(secretView);
                            assertThat(snapshot(h, probes)).isEqualTo(reference);
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                };
                Runnable plain = () -> {
                    try {
                        for (int i = 0; i < 50; i++) {
                            assertThat(snapshot(h, probes)).isEqualTo(reference);
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    }
                };
                Thread a = new Thread(inter);
                Thread b = new Thread(plain);
                Thread c = new Thread(inter);
                a.start();
                b.start();
                c.start();
                a.join();
                b.join();
                c.join();
                assertThat(failure.get()).as("%s: 동시 질의", name).isNull();
            }
        }
        assertThat(withSecret).as("secret 개정이 있는 정답 저장소 수").isGreaterThanOrEqualTo(1);
    }
}
