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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.ExchangeLimits;
import io.github.search5.hg4j.internal.exchange.PartParam;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** S08 R-42: text in the {@code output} part of an answer is reported as {@code remote: } lines; long text keeps only the last 64 KiB (R-116). */
class IntakeOutputPartTest {
    private static List<String> take(byte[] output) throws Exception {
        ByteArrayOutputStream bundle = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(bundle, Bundle2Writer.Compression.NONE)) {
            w.writePart("output", List.<PartParam>of(), output);
            w.finish();
        }
        List<String> lines = new ArrayList<>();
        try (Watchdog wd = new Watchdog(0, 60_000, () -> false);
                Bundle2Writer sink = Bundle2Writer.create(OutputStream.nullOutputStream(), Bundle2Writer.Compression.NONE)) {
            Intake.bundle2(new ByteArrayInputStream(bundle.toByteArray()), sink, ExchangeLimits.of(HgLimits.builder().build()), wd, null,
                    lines::add);
        }
        return lines;
    }

    @Test
    void outputPartBecomesRemoteLines() throws Exception {
        assertThat(take("one\n\ntwo\r\nthree\rfour".getBytes(StandardCharsets.UTF_8)))
                .containsExactly("remote: one", "remote: ", "remote: two", "remote: three", "remote: four");
    }

    @Test
    void onlyTheTailOfAHugeOutputIsKept() throws Exception {
        byte[] big = "x\n".repeat(200_000).concat("last\n").getBytes(StandardCharsets.UTF_8);
        List<String> got = take(big);
        assertThat(got.get(got.size() - 1)).isEqualTo("remote: last");
        assertThat(got.size()).isLessThan(40_000);
    }
}
