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

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 A-54, A-56: 쓰는 동안(덧붙이기, 인라인에서 분리로의 전환 포함) 다른 열기가 같은 저장소를 읽어도 덜 쓰인 항목 때문에
 * 오류가 나거나 이미 읽은 색인과 모순되는 바이트를 읽지 않는다. 쓰는 쪽은 개정마다 압축이 안 되는 1 KiB 를 커밋해 인라인 한도(128 KiB)를 넘긴다.
 * 읽는 쪽은 매번 새로 열어 tip 의 글이 그 개정이 써 둔 글과 같은지 본다.
 */
@Tag("slow")
class ReadWhileWritingTest {
    private static byte[] content(int i) {
        byte[] b = new byte[1024];
        new Random(1000L + i).nextBytes(b);
        return b;
    }

    @Test
    void readersSeeConsistentStateWhileTheRevlogGrowsAndSplits() throws Exception {
        Path dir = SafeFiles.newTempDir("rwhile-");
        try {
            Path repo = dir.resolve("r");
            Hg.init().setDirectory(repo).call().close();
            AtomicBoolean done = new AtomicBoolean();
            List<String> bad = new CopyOnWriteArrayList<>();
            Runnable reader = () -> {
                while (!done.get()) {
                    try (Hg hg = Hg.open(repo)) {
                        NodeId tip = hg.tip().call();
                        if (tip == null) {
                            continue;
                        }
                        int count = 0;
                        try (var c = hg.log().setStart(tip).call()) {
                            for (Object ignored : c) {
                                count++;
                            }
                        }
                        byte[] got = hg.cat().setRevision(tip).setPath("f").call();
                        if (!java.util.Arrays.equals(got, content(count - 1))) {
                            bad.add("rev " + (count - 1) + " 의 글이 다르다");
                        }
                    } catch (Throwable t) {
                        bad.add(t.toString());
                    }
                }
            };
            Thread[] readers = {new Thread(reader), new Thread(reader)};
            try (Hg w = Hg.open(repo)) {
                NodeId parent = null;
                for (int i = 0; i < 260; i++) {
                    if (i == 1) {
                        for (Thread t : readers) { // 첫 개정이 생긴 뒤에 읽기 시작(빈 저장소의 tip 은 읽기 시험이 아니다)
                            t.start();
                        }
                    }
                    parent = w.commit().setParent(parent == null ? new ParentSpec.Root() : new ParentSpec.Node(parent))
                            .setUser(new HgUser("a <a@b>")).setMessage("c" + i).setDate(Instant.EPOCH.atOffset(ZoneOffset.UTC))
                            .addChange(new FileChange.Put("f", FileContent.of(content(i)), null)).call().node();
                }
            } finally {
                done.set(true);
                for (Thread t : readers) {
                    t.join(30_000);
                }
            }
            assertThat(bad).as("읽는 쪽이 본 모순과 오류").isEmpty();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
