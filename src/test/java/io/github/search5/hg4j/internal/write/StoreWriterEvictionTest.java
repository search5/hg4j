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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 동시에 쥐는 filelog 쓰기를 상한({@link StoreWriter#MAX_LIVE_FILELOGS}) 안으로 두고 치웠다 다시 열어도 쓴 바이트, 같은
 * 트랜잭션 안의 조회, 중단의 되돌림이 같다.
 */
class StoreWriterEvictionTest {
    private static final int FILES = StoreWriter.MAX_LIVE_FILELOGS * 3;
    private final List<RepoBuilder> repos = new ArrayList<>();

    @BeforeEach
    void setUp() {
        assumeTrue(TestHg.available());
    }

    @AfterEach
    void tearDown() throws Exception {
        for (RepoBuilder r : repos) {
            r.cleanup();
        }
    }

    private RepoBuilder repo() throws Exception {
        RepoBuilder r = new RepoBuilder();
        repos.add(r);
        return r;
    }

    private static String index(int i) {
        return StoreWriter.fileIndex(("f" + i).getBytes(StandardCharsets.UTF_8));
    }

    /** 파일 i 의 개정 {@code round} 글; 크기가 크면 압축되지 않아 inline 한도를 넘긴다. */
    private static byte[] text(int i, int round, int size) {
        byte[] b = new byte[size];
        new Random(i).nextBytes(b);
        b[0] = 'x';
        byte[] tail = ("\nfile " + i + " round " + round + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] out = java.util.Arrays.copyOf(b, size + tail.length);
        System.arraycopy(tail, 0, out, size, tail.length);
        if (round > 0) {
            new Random(i + 1000L * round).nextBytes(b);
            System.arraycopy(b, 0, out, 0, size);
        }
        return out;
    }

    private static Map<String, String> store(RepoBuilder r) throws IOException {
        Path store = r.hgDir().resolve("store");
        Map<String, String> m = new TreeMap<>();
        try (Stream<Path> s = Files.walk(store)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String name = store.relativize(p).toString();
                if (name.startsWith("data/") || name.equals("fncache") && !name.isEmpty()) {
                    m.put(name, java.util.HexFormat.of().formatHex(Files.readAllBytes(p)));
                }
            }
        }
        return m;
    }

    private void roundRobinEqualsConsecutive(int size) throws Exception {
        RepoBuilder interleaved = repo();
        RepoBuilder consecutive = repo();
        try (Transaction tx = Transaction.open(interleaved.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            List<byte[]> first = new ArrayList<>();
            List<byte[]> second = new ArrayList<>();
            for (int i = 0; i < FILES; i++) {
                first.add(sw.addRevision(index(i), text(i, 0, size), -1, -1, 0));
            }
            for (int i = 0; i < FILES; i++) {
                second.add(sw.addRevision(index(i), text(i, 1, size), 0, -1, 1));
            }
            for (int i = 0; i < FILES; i++) {
                assertThat(sw.count(index(i))).isEqualTo(2);
                assertThat(sw.find(index(i), first.get(i))).isEqualTo(0);
                assertThat(sw.addedNodes(index(i))).containsExactly(first.get(i), second.get(i));
                assertThat(sw.addedText(index(i), first.get(i))).isEqualTo(text(i, 0, size));
                assertThat(sw.hasFileRevision(index(i), second.get(i))).isTrue();
            }
            tx.commit();
        }
        try (Transaction tx = Transaction.open(consecutive.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            for (int i = 0; i < FILES; i++) {
                sw.addRevision(index(i), text(i, 0, size), -1, -1, 0);
                sw.addRevision(index(i), text(i, 1, size), 0, -1, 1);
            }
            tx.commit();
        }
        Map<String, String> a = store(interleaved);
        Map<String, String> b = store(consecutive);
        a.remove("fncache"); // 줄 순서만 쓰는 순서를 따른다
        b.remove("fncache");
        assertThat(a).isEqualTo(b);
    }

    @Test
    void 치웠다_다시_연_inline_revlog_에_이어_써도_바이트와_조회가_같다() throws Exception {
        roundRobinEqualsConsecutive(200);
    }

    @Test
    void 치웠다_다시_연_뒤_분리형으로_바뀌는_revlog_도_바이트가_같다() throws Exception {
        roundRobinEqualsConsecutive(70_000);
    }

    @Test
    void 처음부터_분리형이_되는_파일이_많아도_이어_써진다() throws Exception {
        roundRobinEqualsConsecutive(140_000);
    }

    @Test
    void 중단하면_치워진_revlog_까지_모두_되돌린다() throws Exception {
        RepoBuilder r = repo();
        try (Transaction tx = Transaction.open(r.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            for (int i = 0; i < FILES; i++) {
                sw.addRevision(index(i), text(i, 0, 100), -1, -1, 0);
            }
            tx.commit();
        }
        Map<String, String> before = store(r);
        try (Transaction tx = Transaction.open(r.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            for (int i = 0; i < FILES * 2; i++) {
                int p = i < FILES ? 0 : -1;
                sw.addRevision(index(i), text(i, 1, i % 7 == 0 ? 140_000 : 100), p, -1, 1);
            }
            tx.abort();
        }
        assertThat(store(r)).isEqualTo(before);
    }
}
