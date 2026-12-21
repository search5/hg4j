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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 받기는 LFS 개정마다의 node 확인 자료를 요청 끝까지 쥔다. 원격이 준 긴 포인터 글(추가 키, 복사 경로)을 그대로 쥐지
 * 않아야 하고, 개정 20만 개도 -Xmx256m 안이어야 한다.
 */
@Tag("heavy")
class LfsNodeRetentionHeavyTest {
    private static byte[] pointer(int i, String extra) {
        return ("version https://git-lfs.github.com/spec/v1\noid sha256:" + String.format("%064x", i) + "\nsize 12\n" + extra)
                .getBytes(StandardCharsets.ISO_8859_1);
    }

    @Test
    void longPointerTextIsNotRetained() throws Exception {
        ReceivedChecks checks = new ReceivedChecks(null, null);
        char[] fill = new char[1_000_000];
        Arrays.fill(fill, 'a');
        String longValue = new String(fill);
        for (int i = 0; i < 1000; i++) {
            String extra = i % 2 == 0 ? "x-junk " + longValue + "\n" : "x-hg-copy " + longValue + "\nx-hg-copyrev " + "1".repeat(40) + "\n";
            checks.checkPulledRevision(ChangeApplier.Kind.FILE, new byte[] {'f'}, new byte[20], new byte[20], new byte[20], 0x2000,
                    pointer(i, extra));
        }
    }

    @Test
    void manyRevisionsFit() throws Exception {
        ReceivedChecks checks = new ReceivedChecks(null, null);
        byte[] path = "some/directory/with/a/name/file.bin".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 200_000; i++) {
            checks.checkPulledRevision(ChangeApplier.Kind.FILE, path, new byte[20], new byte[20], new byte[20], 0x2000,
                    pointer(i, "x-is-binary 0\n"));
        }
    }
}
