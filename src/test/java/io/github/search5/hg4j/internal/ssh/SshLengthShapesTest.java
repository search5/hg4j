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

import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S06 T-49a (lengths and counts accept only ASCII digits) and T-62a (the {@code abort: } prefix of the
 * connection-refused message).
 */
class SshLengthShapesTest {
    /** Shapes that must be refused (the text is sent as UTF-8 bytes). */
    private static final String[] REFUSED = {"+4", " 4", "  4", "4 ", "\t4", "\f4", "4\u000b", "4\r", "0_4", "-0", "-1", "_4", "4_",
        "0__4", "４", "٤", "⁴", "4 ", "0x4", "4.0", "abc", ""};
    private static final String[] ACCEPTED = {"4", "004"};

    private static byte[] wire(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String run(ServerFixture fx, String input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(wire(input)), out,
                new ByteArrayOutputStream(), false);
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    @Test
    void argumentLengths() throws Exception {
        try (ServerFixture fx = ServerFixture.linear()) {
            for (String n : ACCEPTED) {
                assertThat(run(fx, "lookup\nkey " + n + "\nnull")).as(n).contains("1 " + "0".repeat(40));
            }
            for (String n : REFUSED) {
                assertThat(run(fx, "lookup\nkey " + n + "\nnull")).as(n).isEmpty();
            }
        }
    }

    @Test
    void starCounts() throws Exception {
        String pairs = "a 0\nb 0\nc 0\nd 0\n";
        try (ServerFixture fx = ServerFixture.linear()) {
            for (String n : ACCEPTED) {
                assertThat(run(fx, "known\nnodes 0\n* " + n + "\n" + pairs)).as(n).isEqualTo("0\n");
            }
            for (String n : REFUSED) {
                assertThat(run(fx, "known\nnodes 0\n* " + n + "\n" + pairs)).as(n).isEmpty();
            }
        }
    }

    /** The chunk length of {@code unbundle} and {@code putlfile}. */
    @Test
    void chunkLengths() throws Exception {
        List<String> failures = new ArrayList<>();
        try (ServerFixture fx = ServerFixture.linear()) {
            Path changelog = fx.repo.resolve(".hg/store/00changelog.i");
            byte[] before = Files.readAllBytes(changelog);
            for (String n : REFUSED) {
                if (n.isEmpty()) {
                    continue; // an empty length line has the same shape as the cases below
                }
                String out = run(fx, "unbundle\nheads 10\n666f726365" + n + "\nHG10UN\n0\n");
                if (!out.equals("0\n")) {
                    failures.add(n + " -> " + out);
                }
                run(fx, "putlfile\nsha 40\n" + "a".repeat(40) + n + "\nabcd0\n");
            }
            assertThat(Files.readAllBytes(changelog)).isEqualTo(before);
            assertThat(fx.repo.resolve(".hg/largefiles")).doesNotExist();
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void theElevenShapesThatCrashTheClientGetThePrefix() {
        for (String m : new String[] {"12", "+12", "-12", "-0", "0", "  12", "12  ", "\t12\t", "\u000b12\f", "1_2",
            "99999999999999999999"}) {
            assertThat(SshSession.rejectText(m)).isEqualTo("abort: " + m);
        }
        assertThat(SshSession.rejectText("12 no")).isEqualTo("12 no");
    }
}
