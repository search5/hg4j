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

import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 마감과 취소 시험용 합성 저장소(실제 hg 로 만든 빈 저장소에 {@link StoreWriter} 로 한 트랜잭션에 쓴다; 만드는 법은
 * {@link TraceChainStore} 와 같다). 모두 파일 이름은 {@link #BIG} 이거나 {@code f0..f19} 다.
 */
public final class DeadlineRepos {
    private DeadlineRepos() {}

    public static final String BIG = "big.txt";

    private static byte[] bigText(int lines, int rev, int every) {
        StringBuilder sb = new StringBuilder(lines * 40);
        for (int i = 0; i < lines; i++) {
            sb.append("line ").append(i);
            if (every > 0 && i % every == 0) {
                sb.append(" edited in ").append(rev);
            }
            sb.append(" abcdefghijklmnopqrstuvwxyz\n");
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * 파일 하나({@link #BIG}, {@code lines} 줄)에 개정 {@code revs} 개: 개정마다 줄 하나만 바꿔 저장 delta 가 아주 작다(연쇄가 길게 이어짐).
     */
    public static Path longChain(int revs, int lines) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        byte[][] text = {bigText(lines, 0, 0)};
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, text[0]), -1, -1, 1_420_070_400L);
            for (int i = 1; i < revs; i++) {
                // 줄 하나의 내용만 바꾼 글(길이는 비슷하게 유지)
                String s = new String(text[0], StandardCharsets.US_ASCII);
                int at = (i * 37) % lines;
                int from = 0;
                for (int k = 0; k < at; k++) {
                    from = s.indexOf('\n', from) + 1;
                }
                int to = s.indexOf('\n', from);
                s = s.substring(0, from) + "line " + at + " rev " + i + " abcdefghijklmnopqrstuvwxyz" + s.substring(to);
                text[0] = s.getBytes(StandardCharsets.US_ASCII);
                rb.commitIn(sw, Map.of(BIG, text[0]), i - 1, -1, 1_420_070_400L + i);
            }
            tx.commit();
        }
        return rb.root;
    }

    /**
     * 파일 하나({@link #BIG}, {@code lines} 줄)에 개정 {@code revs} 개: 개정 0 은 그대로, 개정 k(k 가 1 이상)는 {@code every} 줄마다 한 줄이
     * 개정 번호를 담도록 바뀐다(연속한 두 개정이 줄 수의 {@code 1/every} 만큼 다름: 큰 파일의 diff, cat, annotate 비용 측정용).
     */
    public static Path bigFile(int lines, int revs, int every) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 0, 0)), -1, -1, 1_420_070_400L);
            for (int k = 1; k < revs; k++) {
                rb.commitIn(sw, Map.of(BIG, bigText(lines, k, every)), k - 1, -1, 1_420_070_400L + k);
            }
            tx.commit();
        }
        return rb.root;
    }

    /** 파일 하나({@link #BIG}, {@code lines} 줄)의 두 개정: 둘째는 {@code every} 줄마다 한 줄씩 바뀐다(영역이 아주 많은 한 파일 diff). */
    public static Path bigDiff(int lines, int every) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 0, 0)), -1, -1, 1_420_070_400L);
            rb.commitIn(sw, Map.of(BIG, bigText(lines, 1, every)), 0, -1, 1_420_070_401L);
            tx.commit();
        }
        return rb.root;
    }

    /**
     * 병합이 많은 이력: 줄기에서 곁가지 둘을 내어 다시 병합하기를 {@code groups} 번 되풀이한다(개정 {@code 1 + 3 * groups} 개, 병합 {@code groups} 개).
     * 개정마다 작은 파일({@code f0..f19}) 하나를 고친다. 개정 0 은 모든 파일을 만든다.
     */
    public static Path mergeHeavy(int groups) throws Exception {
        RepoBuilder rb = new RepoBuilder();
        Map<String, Integer> version = new HashMap<>();
        try (Transaction tx = Transaction.open(rb.layout(), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            Map<String, byte[]> first = new HashMap<>();
            for (int f = 0; f < 20; f++) {
                first.put("f" + f, small("f" + f, 0));
                version.put("f" + f, 0);
            }
            rb.commitIn(sw, first, -1, -1, 1_420_070_400L);
            int trunk = 0;
            int next = 1;
            for (int g = 0; g < groups; g++) {
                int a = next++;
                rb.commitIn(sw, edit(version, g * 3), trunk, -1, 1_420_070_400L + a);
                int b = next++;
                rb.commitIn(sw, edit(version, g * 3 + 1), trunk, -1, 1_420_070_400L + b);
                int m = next++;
                rb.commitIn(sw, edit(version, g * 3 + 2), a, b, 1_420_070_400L + m);
                trunk = m;
            }
            tx.commit();
        }
        return rb.root;
    }

    private static Map<String, byte[]> edit(Map<String, Integer> version, int k) {
        String name = "f" + (k % 20);
        int v = version.merge(name, 1, Integer::sum);
        return Map.of(name, small(name, v));
    }

    private static byte[] small(String name, int v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append(name).append(" line ").append(i).append(i == v % 30 ? " v" + v : "").append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
