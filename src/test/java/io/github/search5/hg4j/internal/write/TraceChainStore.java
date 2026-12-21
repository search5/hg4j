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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.format.ChangesetCodec;
import io.github.search5.hg4j.internal.format.ChangesetData;
import io.github.search5.hg4j.internal.format.ExtraEntry;
import io.github.search5.hg4j.internal.format.FilelogText;
import io.github.search5.hg4j.internal.format.ManifestCodec;
import io.github.search5.hg4j.internal.format.ManifestEntry;
import io.github.search5.hg4j.internal.store.RepoLayout;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * 이름 바꾸기 사슬 시험용 저장소(S11 H-8b): 실제 hg 로 만든 빈 저장소에 {@link StoreWriter} 로 선형 이력 {@code n} 개정을 한 트랜잭션에
 * 쓴다. 개정마다 현재 파일에 개정 하나를 더하고, {@code every} 개정마다 파일 이름을 바꾼다(새 파일의 첫 개정이 복사 기록을 가진다). 파일은
 * {@code f0000000} 에서 시작해 이름 바꾸기마다 번호가 하나 늘고, 마지막 개정에서 tip 의 파일은 하나뿐이다. 파일 개정 {@code n} 개를
 * 지나야 끝까지 따라가므로 {@code n} 이 10만을 넘으면 옛 단계 상한(100,000)을 넘는 사슬이다. (hg 의 {@code import} 로 같은 입력을 만들면
 * 10만 개정에 20분이 넘어 직접 쓴다. 결과는 실제 hg 의 {@code status -C} 가 같은 사슬을 보고하는지로 견준다.)
 */
public final class TraceChainStore {
    private TraceChainStore() {}

    public static String name(int k) {
        return String.format("f%07d", k);
    }

    /** 만든 저장소의 이름 바꾸기 횟수. */
    public static int renames(int n, int every) {
        return (n - 1) / every;
    }

    /** 측정용: {@code TraceChainStore <폴더> <개정 수> <이름 바꾸기 간격>} 로 {@code <폴더>/repo} 를 만든다. */
    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        Path repo = build(Path.of(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]));
        System.out.println(repo + " built_ms=" + (System.nanoTime() - t0) / 1_000_000);
    }

    /** {@code root} 아래 {@code repo} 에 저장소를 만들어 돌려준다. */
    public static Path build(Path root, int n, int every) throws Exception {
        Path repo = root.resolve("repo");
        TestHg.Out o = TestHg.run(root, "init", repo.toString());
        if (o.rc() != 0) {
            throw new IllegalStateException(o.out());
        }
        try (Transaction tx = Transaction.open(RepoLayout.open(repo), "commit", List.of(), 0)) {
            StoreWriter sw = new StoreWriter(tx);
            int cur = 0;
            byte[] curNode = null;
            int curFileRev = -1;
            byte[] prevManifestNode = null;
            for (int i = 0; i < n; i++) {
                byte[] content = ("line " + i + "\n").getBytes(StandardCharsets.US_ASCII);
                List<byte[]> files = new ArrayList<>();
                int fp1;
                List<ExtraEntry> meta = List.of();
                if (i > 0 && i % every == 0) {
                    meta = List.of(new ExtraEntry("copy".getBytes(StandardCharsets.US_ASCII), name(cur).getBytes(StandardCharsets.US_ASCII)),
                            new ExtraEntry("copyrev".getBytes(StandardCharsets.US_ASCII),
                                    HexFormat.of().formatHex(curNode).getBytes(StandardCharsets.US_ASCII)));
                    files.add(name(cur).getBytes(StandardCharsets.US_ASCII));
                    cur++;
                    fp1 = -1;
                } else {
                    fp1 = curFileRev;
                }
                files.add(name(cur).getBytes(StandardCharsets.US_ASCII));
                String idx = "data/" + name(cur) + ".i";
                byte[] node = sw.addRevision(idx, FilelogText.build(meta, content), fp1, -1, i);
                curNode = node;
                curFileRev = sw.find(idx, node);
                byte[] mtext = ManifestCodec.serialize(List.of(new ManifestEntry(name(cur).getBytes(StandardCharsets.US_ASCII),
                        HexFormat.of().formatHex(node), "")));
                byte[] mnode = sw.addRevision("00manifest.i", mtext, i - 1, -1, i);
                ChangesetData cd = new ChangesetData(HexFormat.of().formatHex(mnode), "t <t@x>".getBytes(StandardCharsets.UTF_8),
                        1_420_070_400L + i, 0, List.<ExtraEntry>of(), files, ("r" + i).getBytes(StandardCharsets.UTF_8));
                sw.addRevision("00changelog.i", ChangesetCodec.serialize(cd), i - 1, -1, i);
            }
            tx.commit();
        }
        return repo;
    }
}
