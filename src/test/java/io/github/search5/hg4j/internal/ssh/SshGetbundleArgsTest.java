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
package io.github.search5.hg4j.internal.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * Shapes of SSH getbundle arguments (read-rule gap R3b1-12, S06 T-47; V09). The expected values were observed by
 * running {@code serve --stdio} of real hg 7.2 and Rust 7.2.4 on the same repository (one non-public draft with one
 * secret on top) with the same input. Unknown arguments are ignored with one warning line on the error channel; a
 * missing or empty heads means all visible heads; an unknown node and an invisible node in common give the same
 * response (so existence does not leak); an invisible node in heads fails; upper-case hex is accepted; and equal common
 * and heads give an empty bundle.
 */
class SshGetbundleArgsTest {
    private static Path work;
    private static Hg hg;
    private static String pub;
    private static String sec;
    private static final String CAPS = "HG20,bundle2=HG20%0Achangegroup%3D02";

    @BeforeAll
    static void setUp() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        work = SafeFiles.newTempDir("v09g");
        TestHg.run(work, "init", "r");
        Path r = work.resolve("r");
        Files.writeString(r.resolve("a"), "a\n");
        TestHg.run(r, "add", "a");
        TestHg.run(r, "commit", "-m", "pub", "-d", "0 0");
        Files.writeString(r.resolve("a"), "a\nb\n");
        TestHg.run(r, "commit", "-m", "sec", "--secret", "-d", "1 0");
        String log = TestHg.run(r, "log", "--hidden", "-T", "{node}\\n").out();
        String[] n = log.trim().split("\\s+");
        sec = n[0];
        pub = n[1];
        hg = Hg.open(r, OpenOptions.defaults());
    }

    @AfterAll
    static void tearDown() throws IOException {
        if (hg != null) {
            hg.close();
        }
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private record Result(byte[] out, String err) {}

    private static Result run(String input, boolean channel) throws IOException {
        HgSshServer s = HgSshServer.builder(hg, HgServerPolicy.defaults()).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        s.handle(new ByteArrayInputStream(input.getBytes(StandardCharsets.ISO_8859_1)), out, channel ? err : null, false);
        return new Result(out.toByteArray(), err.toString(StandardCharsets.UTF_8));
    }

    private static String gb(String... kv) {
        StringBuilder s = new StringBuilder("getbundle\n* " + kv.length / 2 + "\n");
        for (int i = 0; i < kv.length; i += 2) {
            s.append(kv[i]).append(' ').append(kv[i + 1].length()).append('\n').append(kv[i + 1]);
        }
        return s.toString();
    }

    @Test
    void anUnknownArgumentIsIgnoredWithOneWarningOnTheErrorChannel() throws IOException {
        Result r = run(gb("foo", "x", "heads", pub), true);
        assertThat(r.out()).isNotEmpty();
        assertThat(r.err()).isEqualTo("warning: getbundle ignored unexpected arguments foo\n");
        Result plain = run(gb("heads", pub), true);
        assertThat(r.out()).as("모르는 인자는 응답을 바꾸지 않는다").isEqualTo(plain.out());
        assertThat(plain.err()).isEmpty();
        assertThat(run(gb("foo", "x", "heads", pub), false).out()).as("오류 채널이 없으면 경고는 어디에도 가지 않는다").isEqualTo(r.out());
    }

    @Test
    void severalUnknownArgumentsAreListedOnOneLine() throws IOException {
        Result r = run(gb("bar", "1", "foo", "x", "heads", pub), true);
        assertThat(r.err()).isEqualTo("warning: getbundle ignored unexpected arguments bar,foo\n");
        for (String known : new String[] {"cg", "stream", "phases", "bookmarks", "obsmarkers", "cbattempted", "listkeys", "includepats", "excludepats"}) {
            assertThat(run(gb(known, "", "heads", pub), true).err()).as("아는 인자: " + known).doesNotContain("warning");
        }
        assertThat(run(gb("depth", "1", "heads", pub), true).err()).isEqualTo("warning: getbundle ignored unexpected arguments depth\n");
    }

    @Test
    void missingOrEmptyHeadsMeanEveryVisibleHead() throws IOException {
        byte[] none = run(gb("common", "", "bundlecaps", CAPS), false).out();
        assertThat(none).isNotEmpty();
        assertThat(run(gb("heads", "", "common", "", "bundlecaps", CAPS), false).out()).isEqualTo(none);
        assertThat(run(gb("heads", pub, "common", "", "bundlecaps", CAPS), false).out()).isEqualTo(none);
        assertThat(new String(none, StandardCharsets.ISO_8859_1)).doesNotContain(sec);
    }

    @Test
    void aCommonNodeThatIsUnknownOrHiddenGivesTheSameAnswerSoNothingLeaks() throws IOException {
        byte[] hidden = run(gb("heads", pub, "common", sec, "bundlecaps", CAPS), false).out();
        byte[] unknown = run(gb("heads", pub, "common", "1".repeat(40), "bundlecaps", CAPS), false).out();
        assertThat(hidden).isEqualTo(unknown);
        assertThat(hidden).isEqualTo(run(gb("heads", pub, "common", "", "bundlecaps", CAPS), false).out());
    }

    @Test
    void aHiddenOrMalformedHeadsNodeFailsWithoutAnAnswer() throws IOException {
        for (String heads : new String[] {sec, "Z", "ff".repeat(20)}) {
            Result r = run(gb("heads", heads, "common", "", "bundlecaps", CAPS) + "heads\n", true);
            assertThat(r.out()).as(heads).isEmpty();
            assertThat(r.err()).as(heads).startsWith("abort: ").doesNotContain(work.toString()).doesNotContain("Exception");
        }
        Result z = run(gb("heads", pub, "common", "Z", "bundlecaps", CAPS), true);
        assertThat(z.out()).isEmpty();
        assertThat(z.err()).startsWith("abort: ");
    }

    @Test
    void upperCaseHexIsAcceptedAndCommonEqualToHeadsGivesAnEmptyBundle() throws IOException {
        byte[] lower = run(gb("heads", pub, "common", "", "bundlecaps", CAPS), false).out();
        assertThat(run(gb("heads", pub.toUpperCase(java.util.Locale.ROOT), "common", "", "bundlecaps", CAPS), false).out()).isEqualTo(lower);
        assertThat(run(gb("heads", pub + " " + pub, "common", "", "bundlecaps", CAPS), false).out()).isEqualTo(lower);
        byte[] empty = run(gb("heads", pub, "common", pub, "bundlecaps", CAPS), false).out();
        assertThat(empty).hasSize(12);
        assertThat(new String(empty, 0, 4, StandardCharsets.ISO_8859_1)).isEqualTo("HG20");
    }
}
