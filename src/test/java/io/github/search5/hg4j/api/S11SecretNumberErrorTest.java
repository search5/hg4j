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
 * S11 V-1, R-2, V-3 (read hardening R3b3-24): when a secret revision is addressed by number in the default scope, the error kind may be either
 * hidden or unknown, but the error message must not carry the secret's node, description or path. Being distinguishable from an out-of-range
 * number error is acceptable, because hg also treats revision numbers as public.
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
                    // negative numbers (counting from the end) follow the same rule
                }
            }
            assertThat(secretNumbers).as("secret 개정이 있는 저장소").isNotEmpty();
            // a secret revision addressed by a negative number behaves the same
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
