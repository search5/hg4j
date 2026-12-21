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
package io.github.search5.hg4j.internal.exchange.apply;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.common.DeltaCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** P1: 바뀐 줄만 검사하는 증분 검사가 처음부터 끝까지 검사하는 것과 같은 결과와 같은 오류를 낸다. */
class ManifestCheckTest {
    private static final String HEX40 = "0123456789abcdef0123456789abcdef01234567";

    private static byte[] manifest(String... paths) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String p : paths) {
            out.writeBytes(p.getBytes(StandardCharsets.ISO_8859_1));
            out.write(0);
            out.writeBytes(HEX40.getBytes(StandardCharsets.ISO_8859_1));
            out.write('\n');
        }
        return out.toByteArray();
    }

    /** 처음부터 검사한 결과: null 이면 통과, 아니면 모양이 틀렸는지. */
    private static Boolean full(byte[] text) {
        try {
            new ManifestCheck().checkFully(text);
            return null;
        } catch (ManifestCheck.Problem p) {
            return p.malformed;
        }
    }

    private static Boolean incremental(ManifestCheck check, byte[] text, byte[] base, byte[] delta) {
        try {
            check.check(text, base, delta);
            return null;
        } catch (ManifestCheck.Problem p) {
            return p.malformed;
        }
    }

    @Test
    void anInvalidPathInAChangedLineIsRejectedOnTheIncrementalPathToo() throws IOException {
        byte[] m0 = manifest("a/one.txt", "b/two.txt", "c/three.txt");
        ManifestCheck c = new ManifestCheck();
        assertThat(incremental(c, m0, new byte[0], DeltaCodec.make(new byte[0], m0, true))).isNull();
        byte[] m1 = manifest("a/one.txt", ".hg/evil", "c/three.txt");
        byte[] d = DeltaCodec.make(m0, m1, true);
        assertThat(full(m1)).isEqualTo(false);
        assertThat(incremental(c, m1, m0, d)).isEqualTo(false);
    }

    @Test
    void aMalformedLineIsReportedBeforeAnInvalidPath() throws IOException {
        byte[] m0 = manifest("a", "b", "c");
        ManifestCheck c = new ManifestCheck();
        c.check(m0, new byte[0], DeltaCodec.make(new byte[0], m0, true));
        byte[] bad = manifest("a", ".hg/x", "c");
        byte[] cut = new byte[bad.length + 5];
        System.arraycopy(bad, 0, cut, 0, bad.length);
        System.arraycopy("zz\0yy\n".getBytes(StandardCharsets.ISO_8859_1), 0, cut, bad.length, 5); // 짧은 줄
        byte[] d = DeltaCodec.make(m0, cut, true);
        assertThat(full(cut)).isEqualTo(true);
        assertThat(incremental(c, cut, m0, d)).isEqualTo(true);
    }

    @Test
    void aBaseThatWasNotCheckedIsCheckedFully() {
        byte[] other = manifest(".hg/evil");
        byte[] text = manifest(".hg/evil", "ok");
        ManifestCheck c = new ManifestCheck();
        // 바탕이 검사를 통과한 글이 아니면 바뀌지 않은 줄도 검사한다
        assertThatThrownBy(() -> c.check(text, other, new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}))
                .isInstanceOf(ManifestCheck.Problem.class);
    }

    @Test
    void randomEditsAgreeWithTheFullCheck() throws IOException {
        Random r = new Random(7);
        String[] good = {"a", "dir/b", "dir/sub/c.txt", "d e", "x/y/z", "k"};
        String[] odd = {".hg/h", "a//b", "../up", "", "/abs", "dir/.hg/q"};
        for (int round = 0; round < 400; round++) {
            ManifestCheck c = new ManifestCheck();
            int n = 1 + r.nextInt(8);
            String[] paths = new String[n];
            for (int i = 0; i < n; i++) {
                paths[i] = good[r.nextInt(good.length)] + i;
            }
            byte[] base = manifest(paths);
            assertThat(incremental(c, base, new byte[0], DeltaCodec.make(new byte[0], base, true))).isNull();
            for (int step = 0; step < 6; step++) {
                String[] edited = paths.clone();
                int k = r.nextInt(n);
                switch (r.nextInt(4)) {
                    case 0 -> edited[k] = odd[r.nextInt(odd.length)] + "q";
                    case 1 -> edited[k] = good[r.nextInt(good.length)] + "n" + step;
                    default -> { }
                }
                byte[] text = manifest(edited);
                if (r.nextInt(6) == 0) { // 줄 중간을 바꾸어 줄 경계에 걸친 조각을 만든다
                    text = text.clone();
                    int at = r.nextInt(text.length);
                    text[at] = (byte) (r.nextBoolean() ? 0 : '\n');
                }
                byte[] d = DeltaCodec.make(base, text, false); // 줄 경계에 맞지 않을 수 있는 delta
                Boolean want = full(text);
                assertThat(incremental(c, text, base, d)).as("round %d step %d", round, step).isEqualTo(want);
                if (want == null) {
                    base = text;
                    paths = edited;
                } else {
                    break;
                }
            }
        }
    }
}
