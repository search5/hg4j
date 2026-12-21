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

import io.github.search5.hg4j.internal.revlog.Revlog;
import io.github.search5.hg4j.internal.txn.Transaction;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * S13 M-6, M-10: 다시 열 수 있는 글({@link TextSource})에서 새 개정을 쓰는 길은 파일에서 쓰는 길({@code addRevisionFromFile})과 저장 바이트가 같다.
 * 32 MiB 이하는 메모리 길, 넘으면 흘려 쓰는 길(전체 글 또는 앞 개정에 대한 delta)이다. 글은 임시 파일 없이 만든 스트림에서 읽는다.
 */
class AddRevisionStreamTest {
    private static byte[] text(int len, int seed, int editAt) {
        byte[] t = new byte[len];
        new Random(seed).nextBytes(t);
        t[0] = 'a';
        if (editAt >= 0) {
            t[editAt] ^= 0x55;
        }
        return t;
    }

    private static void run(boolean fromStream, RepoBuilder b, byte[][] texts, AtomicInteger opens) throws Exception {
        for (int i = 0; i < texts.length; i++) {
            byte[] t = texts[i];
            try (Transaction tx = Transaction.open(b.layout(), "x", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                if (fromStream) {
                    sw.addRevisionStream("data/f.i", () -> {
                        opens.incrementAndGet();
                        return new ByteArrayInputStream(t);
                    }, t.length, i - 1, -1, i, null);
                } else {
                    Path f = Files.createTempFile(b.root, "t", ".bin");
                    Files.write(f, t);
                    sw.addRevisionFromFile("data/f.i", f, t.length, i - 1, -1, i);
                }
                tx.commit();
            }
        }
    }

    private void same(int len) throws Exception {
        byte[][] texts = {text(len, 1, -1), text(len, 1, len / 2), text(len + 10, 2, -1)};
        RepoBuilder a = new RepoBuilder();
        RepoBuilder s = new RepoBuilder();
        try {
            AtomicInteger opens = new AtomicInteger();
            run(false, a, texts, opens);
            run(true, s, texts, opens);
            assertThat(opens.get()).isGreaterThanOrEqualTo(texts.length);
            Path ai = a.root.resolve(".hg/store/data/f.i");
            Path si = s.root.resolve(".hg/store/data/f.i");
            assertThat(Files.readAllBytes(si)).isEqualTo(Files.readAllBytes(ai));
            Path ad = a.root.resolve(".hg/store/data/f.d");
            Path sd = s.root.resolve(".hg/store/data/f.d");
            assertThat(Files.exists(sd)).isEqualTo(Files.exists(ad));
            if (Files.exists(ad)) {
                assertThat(Files.readAllBytes(sd)).isEqualTo(Files.readAllBytes(ad));
            }
            Revlog rl = Revlog.open(si, sd);
            for (int i = 0; i < texts.length; i++) {
                assertThat(rl.rawText(i)).isEqualTo(texts[i]);
            }
        } finally {
            a.cleanup();
            s.cleanup();
        }
    }

    @Test
    void 메모리_길_크기의_글은_파일에서_쓴_것과_저장_바이트가_같다() throws Exception {
        same(1 << 20);
    }

    @Test
    void 흘려_쓰는_길_크기의_글은_파일에서_쓴_것과_저장_바이트가_같다() throws Exception {
        same((32 << 20) + 4096);
    }

    @Test
    void 알려_준_node_는_다시_해시하지_않고_같은_node_의_개정은_쓰지_않는다() throws Exception {
        RepoBuilder b = new RepoBuilder();
        try {
            byte[] t = text(1 << 16, 3, -1);
            byte[] node;
            try (Transaction tx = Transaction.open(b.layout(), "x", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                node = sw.addRevisionStream("data/f.i", () -> (InputStream) new ByteArrayInputStream(t), t.length, -1, -1, 0, null);
                tx.commit();
            }
            try (Transaction tx = Transaction.open(b.layout(), "x", List.of(), 0)) {
                StoreWriter sw = new StoreWriter(tx);
                byte[] again = sw.addRevisionStream("data/f.i", () -> (InputStream) new ByteArrayInputStream(t), t.length, -1, -1, 1, node);
                assertThat(again).isEqualTo(node);
                assertThat(sw.count("data/f.i")).isEqualTo(1);
                tx.commit();
            }
        } finally {
            b.cleanup();
        }
    }
}
