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
package io.github.search5.hg4j.internal.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * P1: 메모리 판 {@code DeltaCodec.apply(byte[], byte[])} 가 흐름 판과 결과와 오류(종류와 글)가 같다. 개정마다 바탕을 두 번 복사하던 것을
 * 결과 크기를 먼저 정해 한 번에 만든다. 또 {@code changedRanges} 가 결과 글에서 바뀐 자리를 정확히 가리킨다.
 */
class DeltaCodecInMemoryApplyTest {
    private static byte[] streaming(byte[] base, byte[] delta) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DeltaCodec.apply(new DeltaCodec.BaseSource() {
            @Override
            public long length() {
                return base.length;
            }

            @Override
            public void readFully(long position, byte[] dst, int off, int len) {
                System.arraycopy(base, (int) position, dst, off, len);
            }
        }, new ByteArrayInputStream(delta), out);
        return out.toByteArray();
    }

    private static String outcome(Callable c) {
        try {
            return "ok:" + java.util.HexFormat.of().formatHex(c.call());
        } catch (IOException e) {
            return e.getClass().getName() + ":" + e.getMessage();
        }
    }

    private interface Callable {
        byte[] call() throws IOException;
    }

    private static byte[] randomText(Random r, int n) {
        byte[] t = new byte[n];
        for (int i = 0; i < n; i++) {
            t[i] = (byte) (r.nextInt(5) == 0 ? '\n' : 'a' + r.nextInt(4));
        }
        return t;
    }

    @Test
    void randomValidDeltasGiveTheSameTextAsTheStreamingVersion() throws IOException {
        Random r = new Random(1);
        for (int i = 0; i < 400; i++) {
            byte[] base = randomText(r, r.nextInt(300));
            byte[] next = randomText(r, r.nextInt(300));
            if (r.nextBoolean() && base.length > 20) { // 닮은 글: 가운데만 바뀜
                next = base.clone();
                int at = r.nextInt(next.length - 5);
                next[at] = 'Z';
                next[at + 2] = '\n';
            }
            byte[] delta = DeltaCodec.make(base, next, false);
            assertThat(DeltaCodec.apply(base, delta)).isEqualTo(next).isEqualTo(streaming(base, delta));
        }
    }

    @Test
    void brokenDeltasFailTheSameWayAsTheStreamingVersion() {
        Random r = new Random(2);
        for (int i = 0; i < 3000; i++) {
            byte[] base = randomText(r, 1 + r.nextInt(60));
            byte[] delta = new byte[r.nextInt(80)];
            r.nextBytes(delta);
            if (delta.length >= 12 && r.nextBoolean()) { // 머리를 그럴듯하게: 위치는 작게, 길이는 남은 자료 안팎
                for (int k = 0; k < 3; k++) {
                    delta[k * 4] = 0;
                    delta[k * 4 + 1] = 0;
                    delta[k * 4 + 2] = 0;
                    delta[k * 4 + 3] = (byte) r.nextInt(base.length + 2);
                }
                delta[11] = (byte) Math.min(delta[11] & 0xff, Math.max(0, delta.length - 12 + r.nextInt(3) - 1));
            }
            final byte[] d = delta;
            assertThat(outcome(() -> DeltaCodec.apply(base, d))).as("delta %d", i).isEqualTo(outcome(() -> streaming(base, d)));
        }
    }

    @Test
    void changedRangesPointAtTheReplacedPartsOfTheResult() throws IOException {
        Random r = new Random(3);
        for (int i = 0; i < 300; i++) {
            byte[] base = randomText(r, r.nextInt(200));
            byte[] next = base.clone();
            for (int k = r.nextInt(4); k >= 0 && next.length > 4; k--) {
                next[r.nextInt(next.length)] = (byte) ('0' + r.nextInt(9));
            }
            if (r.nextBoolean()) {
                next = java.util.Arrays.copyOf(next, Math.max(0, next.length - r.nextInt(10)));
            }
            byte[] delta = DeltaCodec.make(base, next, false);
            byte[] out = DeltaCodec.apply(base, delta);
            int[] ranges = DeltaCodec.changedRanges(base, delta);
            // 바뀌지 않은 자리(범위 밖)의 바이트 수 + 지운 바탕의 바이트 수 = 바탕의 길이
            int outside = out.length;
            for (int k = 0; k < ranges.length; k += 2) {
                assertThat(ranges[k]).isLessThanOrEqualTo(ranges[k + 1]);
                outside -= ranges[k + 1] - ranges[k];
            }
            // delta 의 각 조각 [시작, 끝) 이 지우는 바탕 바이트 수를 조각 머리(시작, 끝, 길이 각 4바이트)에서 직접 센다
            int deleted = 0;
            java.nio.ByteBuffer hunks = java.nio.ByteBuffer.wrap(delta);
            while (hunks.hasRemaining()) {
                int start = hunks.getInt();
                int end = hunks.getInt();
                int len = hunks.getInt();
                deleted += end - start;
                hunks.position(hunks.position() + len);
            }
            assertThat(outside).isGreaterThanOrEqualTo(0).isEqualTo(base.length - deleted);
            // 범위 밖의 글은 바탕에서 차례로 복사한 것이다: 범위를 건너뛴 결과의 이음매를 바탕과 맞춰 본다
            ByteArrayOutputStream kept = new ByteArrayOutputStream();
            int at = 0;
            for (int k = 0; k < ranges.length; k += 2) {
                kept.write(out, at, ranges[k] - at);
                at = ranges[k + 1];
            }
            kept.write(out, at, out.length - at);
            byte[] keptBytes = kept.toByteArray();
            // 남은 바탕 조각은 바탕의 부분 수열이다(순서를 지킨 채 일부가 지워졌을 뿐)
            int bi = 0;
            for (byte b : keptBytes) {
                while (bi < base.length && base[bi] != b) {
                    bi++;
                }
                assertThat(bi).as("kept byte comes from the base").isLessThan(base.length);
                bi++;
            }
        }
    }
}
