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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.txn.Transaction;
import io.github.search5.hg4j.internal.txn.TxnException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S01 F-72(구현 시험 항목, 정답 없음): 판 0 revlog 에는 LFS 표시(0x2000)와 censor 표시(0x8000)를 쓸 수 없다(오류, 아무것도 쓰지 않음).
 * 표시가 없는 개정은 판 0 에도 더해진다.
 */
class V0RevlogWriteRulesTest {
    private static final String INDEX = "data/v0.txt.i";

    /** 개정 하나가 든 판 0 revlog 를 손으로 만든다(색인 76바이트 항목, 데이터는 {@code .d}). */
    private static byte[] seed(Path hg) throws Exception {
        byte[] node = io.github.search5.hg4j.internal.revlog.NodeHash.of(new byte[20], new byte[20],
                "hello\n".getBytes(StandardCharsets.ISO_8859_1));
        byte[] chunk = "uhello\n".getBytes(StandardCharsets.ISO_8859_1);
        ByteBuffer e = ByteBuffer.allocate(76);
        e.putInt(0).putInt(chunk.length).putInt(0).putInt(0);
        e.put(new byte[20]).put(new byte[20]).put(node);
        Path dir = hg.resolve("store/data");
        Files.createDirectories(dir);
        Files.write(dir.resolve("v0.txt.i"), e.array());
        Files.write(dir.resolve("v0.txt.d"), chunk);
        return node;
    }

    private static byte[] node(int b) {
        byte[] n = new byte[20];
        java.util.Arrays.fill(n, (byte) b);
        return n;
    }

    private static long size(Path p) throws Exception {
        return Files.exists(p) ? Files.size(p) : -1;
    }

    @Test
    void 판_0_revlog_에는_LFS_와_censor_표시를_쓸_수_없다() throws Exception {
        RepoBuilder r = new RepoBuilder();
        try {
            byte[] first = seed(r.hgDir());
            Path i = r.hgDir().resolve("store/data/v0.txt.i");
            Path d = r.hgDir().resolve("store/data/v0.txt.d");
            long iSize = size(i);
            long dSize = size(d);
            for (int flags : new int[] {0x2000, 0x8000, 0x2000 | 0x8000}) {
                try (Transaction tx = Transaction.open(r.layout(), "x", List.of(), 0)) {
                    StoreWriter sw = new StoreWriter(tx);
                    assertThatThrownBy(() -> sw.addReceived(INDEX, node(0x22), "more\n".getBytes(StandardCharsets.ISO_8859_1), 0, -1, 1, flags))
                            .as("flags 0x%x", flags).isInstanceOf(TxnException.class);
                }
                assertThat(size(i)).isEqualTo(iSize);
                assertThat(size(d)).isEqualTo(dSize);
            }
            // 표시가 없는 개정은 된다
            try (Transaction tx = Transaction.open(r.layout(), "x", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                sw.addReceived(INDEX, node(0x33), "more\n".getBytes(StandardCharsets.ISO_8859_1), 0, -1, 1, 0);
                tx.commit();
            }
            assertThat(size(i)).isEqualTo(iSize + 76);
            assertThat(first).hasSize(20);
        } finally {
            r.cleanup();
        }
    }
}
