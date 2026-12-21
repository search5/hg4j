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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S05 W-39a (audit gap, T-2; heavy, -Xmx256m): when the answer of a {@code batch} made of many chained {@code branchmap ;} exceeds
 * 32 MiB it ends with {@code fail} and the server keeps answering. In a {@code batch} that starts with a write, the result of the
 * pushkey already executed is kept.
 */
@Tag("heavy")
class S05BatchHeavyTest {
    private static final String TIP = "bad81ee0f28c44af83e0a2de782d0e667afbcfd7";

    private static String many(String prefix, int count) {
        StringBuilder sb = new StringBuilder(prefix);
        for (int i = 0; i < count; i++) {
            sb.append(";branchmap ");
        }
        return sb.toString();
    }

    @Test
    void w39aA32MiBBatchAnswerFailsAndTheServerKeepsAnswering() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            assertThat(f.http("batch", "cmds", many("branchmap ", 900_000)).kind()).isEqualTo("fail");
            assertThat(f.http("heads").kind()).isEqualTo("text");
        }
    }

    @Test
    void w39aAPushkeyBeforeTheOversizedReadsIsKept() throws Exception {
        try (WireFixture f = WireFixture.of("W1-linear", "")) {
            String cmds = many("pushkey namespace=bookmarks,key=w39aheavy,old=,new=" + TIP, 900_000);
            assertThat(f.http("batch", "cmds", cmds).kind()).isEqualTo("fail");
            assertThat(Files.readString(f.repo.resolve(".hg/bookmarks"))).contains("w39aheavy");
            assertThat(f.http("heads").kind()).isEqualTo("text");
        }
    }
}
