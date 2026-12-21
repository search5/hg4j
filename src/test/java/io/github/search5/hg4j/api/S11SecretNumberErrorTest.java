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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.Vectors;

/**
 * S11 V-1, R-2, V-3(읽기 보강 R3b3-24): 기본 범위에서 번호로 지정한 secret 개정의 오류 종류는 hidden 이나 unknown 어느 쪽이어도 되지만
 * 오류 글에 secret 의 node, 설명, 경로를 더 싣지 않는다. 번호 범위 밖의 오류와 구별되어도 번호는 hg 도 공개이므로 허용된다.
 */
class S11SecretNumberErrorTest {
    @Test
    void numberOfASecretRevisionFailsWithoutLeakingItsContent() throws Exception {
        Path repo = Vectors.bundle("S11", "repos.tar.xz").master().resolve("basic");
        try (Hg secret = Hg.open(repo).includingSecret(); Hg visible = Hg.open(repo)) {
            List<Integer> secretNumbers = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                String hex;
                try {
                    hex = secret.resolve().setName(Integer.toString(i)).call().toHex();
                } catch (HgException e) {
                    break;
                }
                try {
                    visible.resolve().setName(Integer.toString(i)).call();
                } catch (HgException e) {
                    secretNumbers.add(i);
                    assertThat(e.kind()).as("번호 %d", i).isIn(HgErrorKind.HIDDEN, HgErrorKind.UNKNOWN);
                    assertThat(e.getMessage()).doesNotContain(hex).doesNotContain(hex.substring(0, 8));
                    String desc = secret.changesets().addNode(secret.resolve().setName(hex).call()).call().values().iterator().next().description();
                    assertThat(e.getMessage()).doesNotContain(desc.trim());
                    // 음수 번호(뒤에서부터)도 같은 규칙
                }
            }
            assertThat(secretNumbers).as("secret 개정이 있는 저장소").isNotEmpty();
            // 음수 번호가 가리키는 secret 도 같다
            int count = 0;
            while (true) {
                try {
                    secret.resolve().setName(Integer.toString(count)).call();
                    count++;
                } catch (HgException e) {
                    break;
                }
            }
            for (int back = 1; back <= count; back++) {
                String name = "-" + back;
                try {
                    visible.resolve().setName(name).call();
                } catch (HgException e) {
                    assertThat(e.kind()).as(name).isIn(HgErrorKind.HIDDEN, HgErrorKind.UNKNOWN);
                }
            }
        }
    }
}
