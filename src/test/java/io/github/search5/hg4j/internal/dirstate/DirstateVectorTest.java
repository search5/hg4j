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
package io.github.search5.hg4j.internal.dirstate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.search5.hg4j.internal.TestRepos;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;
import vectors.SafeFiles;
import vectors.Vectors;

/** S01 section 14: reading dirstate v1 and v2 (22 reference dirstates), handling of corruption (F-83) and of a missing file (F-80). */
class DirstateVectorTest {
    private static String describe(Path repo) throws IOException {
        RepoLayout l = RepoLayout.open(repo);
        byte[][] p = Dirstate.readParents(l);
        List<String> es = new ArrayList<>();
        for (DirstateEntry e : Dirstate.readEntries(l)) {
            es.add(Hex.encode(e.path()) + ":" + e.bits() + ":" + (e.copySource() == null ? "" : Hex.encode(e.copySource())));
        }
        return Hex.encode(p[0]) + " " + Hex.encode(p[1]) + " " + es;
    }

    @Test
    void 정답_dirstate_22건_v1_v2() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            int n = 0;
            List<String> bad = new ArrayList<>();
            for (Map<String, Object> r : Vectors.jsonl("S01", "expected2.jsonl.xz")) {
                if (!"dirstate".equals(r.get("k"))) {
                    continue;
                }
                n++;
                List<String> es = new ArrayList<>();
                for (Object e : Json.list(r.get("entries"))) {
                    List<Object> l = Json.list(e);
                    es.add(Json.str(l.get(0)) + ":" + Json.str(l.get(1)) + ":" + Json.str(l.get(2)));
                }
                String want = Json.str(r.get("p1")) + " " + Json.str(r.get("p2")) + " " + es;
                String repo = Json.str(r.get("repo"));
                String got;
                try {
                    got = describe(dir.resolve(repo));
                } catch (Exception e) {
                    got = e.toString();
                }
                if (!want.equals(got)) {
                    bad.add(repo + " " + got);
                }
            }
            assertThat(n).isEqualTo(22);
            assertThat(bad).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static void damaged(String name, UnaryOperator<byte[]> docket, UnaryOperator<byte[]> data, boolean deleteData)
            throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path hg = dir.resolve("dirstate2-R/.hg");
            Path ds = hg.resolve("dirstate");
            Files.write(ds, docket.apply(Files.readAllBytes(ds)));
            Path dataFile;
            try (Stream<Path> s = Files.list(hg)) {
                dataFile = s.filter(p -> p.getFileName().toString().startsWith("dirstate.")).findFirst().orElseThrow();
            }
            if (deleteData) {
                Files.delete(dataFile);
            } else {
                Files.write(dataFile, data.apply(Files.readAllBytes(dataFile)));
            }
            RepoLayout l = RepoLayout.open(dir.resolve("dirstate2-R"));
            assertThrows(IOException.class, () -> Dirstate.readEntries(l), name);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void F83_v2_손상은_오류이다() throws Exception {
        UnaryOperator<byte[]> same = b -> b;
        damaged("표식", b -> {
            byte[] c = b.clone();
            System.arraycopy("dirstate-v3\n".getBytes(), 0, c, 0, 12);
            return c;
        }, same, false);
        damaged("짧은 도킷", b -> java.util.Arrays.copyOf(b, 100), same, false);
        damaged("짧은 데이터", same, b -> java.util.Arrays.copyOf(b, 50), false);
        damaged("데이터 없음", same, same, true);
        damaged("루트 위치", b -> {
            byte[] c = b.clone();
            c[76] = 0;
            c[77] = (byte) 0xff;
            c[78] = (byte) 0xff;
            c[79] = (byte) 0xff;
            return c;
        }, same, false);
    }

    @Test
    void F83_도킷과_데이터_뒤의_쓰레기는_정상이다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            String before = describe(dir.resolve("dirstate2-R"));
            Path hg = dir.resolve("dirstate2-R/.hg");
            Files.write(hg.resolve("dirstate"), concat(Files.readAllBytes(hg.resolve("dirstate")), "zzzzzzzzzz".getBytes()));
            try (Stream<Path> s = Files.list(hg)) {
                Path data = s.filter(p -> p.getFileName().toString().startsWith("dirstate.")).findFirst().orElseThrow();
                Files.write(data, concat(Files.readAllBytes(data), "zzzzzzzzzzzzz".getBytes()));
            }
            assertThat(describe(dir.resolve("dirstate2-R"))).isEqualTo(before);
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    @Test
    void F80_dirstate_가_없거나_길이_0_이면_부모는_null_node_이고_항목은_없다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path ds = dir.resolve("dirstate1-S/.hg/dirstate");
            Files.write(ds, new byte[0]);
            RepoLayout l = RepoLayout.open(dir.resolve("dirstate1-S"));
            assertThat(Dirstate.readParents(l)).isEqualTo(new byte[][] {new byte[20], new byte[20]});
            assertThat(Dirstate.readEntries(l)).isEmpty();
            Files.delete(ds);
            assertThat(Dirstate.readParents(l)).isEqualTo(new byte[][] {new byte[20], new byte[20]});
            assertThat(Dirstate.readEntries(l)).isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    @Test
    void v1_이_잘리면_오류이다() throws Exception {
        Path dir = TestRepos.s01Repos2();
        try {
            Path ds = dir.resolve("dirstate1-S/.hg/dirstate");
            byte[] b = Files.readAllBytes(ds);
            Files.write(ds, java.util.Arrays.copyOf(b, b.length - 3));
            RepoLayout l = RepoLayout.open(dir.resolve("dirstate1-S"));
            assertThrows(IOException.class, () -> Dirstate.readEntries(l));
            Files.write(ds, java.util.Arrays.copyOf(b, 30));
            assertThrows(IOException.class, () -> Dirstate.readParents(l));
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
