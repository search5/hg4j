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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S02 C-4a, S03 8.5, J-6: whether the two lines {@code transaction abort!} and {@code rollback completed} are present.
 */
class TxnAbortLinesTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[phases]\npublish = False\n";

    private static void commit(Path r, String file) throws Exception {
        Files.writeString(r.resolve(file), file + "\n");
        assertThat(TestHg.run(r, "ci", "-qAm", file, "-d", "0 0").rc()).isZero();
    }

    private static boolean lines(String text) {
        boolean abort = text.contains("transaction abort!");
        assertThat(text.contains("rollback completed")).as(text).isEqualTo(abort);
        return abort;
    }

    /** A push from a real hg client that one hook rejects. */
    private static String push(Path work, String name, String hook, boolean newCommit, List<String> clientSteps, String... pushArgs)
            throws Exception {
        Path server = work.resolve(name);
        TestHg.run(work, "init", server.toString());
        commit(server, "a");
        TestHg.run(server, "phase", "-qfd", "-r", "0");
        Path client = work.resolve(name + "-c");
        assertThat(TestHg.run(work, "clone", "-q", "--pull", server.toString(), client.toString()).rc()).isZero();
        if (newCommit) {
            commit(client, "b");
        }
        for (String step : clientSteps) {
            assertThat(TestHg.run(client, step.split(" ")).rc()).as(step).isZero();
        }
        Files.writeString(server.resolve(".hg/hgrc"), RC + "[hooks]\n" + hook + " = exit 1\n");
        try (Hg hg = Hg.open(server, OpenOptions.defaults());
                SshBridge ssh = new SshBridge(hg, Map.of(), work, true, HgServerPolicy.defaults())) {
            List<String> args = new ArrayList<>(List.of("--config", "ui.ssh=" + ssh.uiSsh(), "push"));
            args.addAll(List.of(pushArgs));
            args.add("ssh://x@localhost/repo");
            TestHg.Out o = TestHg.run(client, args.toArray(new String[0]));
            assertThat(o.out()).as(name).contains("hook");
            return o.out();
        }
    }

    @Test
    void rejectionsBeforeAnythingIsListedPrintNeitherLine() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("c4a-");
        try {
            for (String hook : new String[] {"prelock", "pretxnopen", "prechangegroup"}) {
                assertThat(lines(push(work, "cs-" + hook, hook, true, List.of(), "-f"))).as(hook).isFalse();
            }
            for (String hook : new String[] {"pretxnopen", "pretxnclose", "pretxnclose-bookmark", "prepushkey"}) {
                assertThat(lines(push(work, "bm-" + hook, hook, false, List.of("bookmark -r 0 X"), "-B", "X"))).as("bookmark " + hook)
                        .isFalse();
            }
            for (String hook : new String[] {"pretxnopen", "pretxnclose", "pretxnclose-phase"}) {
                assertThat(lines(push(work, "ph-" + hook, hook, false, List.of("phase -p -r 0")))).as("phase " + hook).isFalse();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aRejectedChangesetPushPrintsBothLines() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("c4a-");
        try {
            for (String hook : new String[] {"pretxnchangegroup", "pretxnclose"}) {
                assertThat(lines(push(work, "cs-" + hook, hook, true, List.of()))).as(hook).isTrue();
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** An {@code unbundle} that sends the body directly; returns the text of the error channel. */
    private static String unbundle(Path repo, byte[] body) throws Exception {
        ByteArrayOutputStream in = new ByteArrayOutputStream();
        in.write("unbundle\nheads 10\n666f726365".getBytes(StandardCharsets.US_ASCII));
        in.write((body.length + "\n").getBytes(StandardCharsets.US_ASCII));
        in.write(body);
        in.write("0\n".getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (Hg hg = Hg.open(repo, OpenOptions.defaults())) {
            HgSshServer.builder(hg, HgServerPolicy.defaults()).build().handle(new ByteArrayInputStream(in.toByteArray()), out, err, false);
        }
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aStartedChangegroupPrintsBothLinesEvenWithoutNewBytes() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("c4a-");
        try {
            Path full = work.resolve("full");
            TestHg.run(work, "init", full.toString());
            commit(full, "a");
            TestHg.run(full, "bundle", "-q", "-a", "-t", "none-v1", work.resolve("v1.hg").toString());
            byte[] v1 = Files.readAllBytes(work.resolve("v1.hg"));
            // An empty repository: a bundle that is only a header, and a bundle cut off in the middle of a chunk.
            for (int len : new int[] {6, 40, v1.length - 6}) {
                Path empty = work.resolve("empty" + len);
                TestHg.run(work, "init", empty.toString());
                Files.writeString(empty.resolve(".hg/hgrc"), RC);
                assertThat(lines(unbundle(empty, java.util.Arrays.copyOf(v1, len)))).as("cut at " + len).isTrue();
            }
            // A changeset the repository already has: even though nothing is added, a {@code pretxnclose} rejection
            // still produces both lines.
            Files.writeString(full.resolve(".hg/hgrc"), RC + "[hooks]\npretxnclose = exit 1\n");
            String got = unbundle(full, v1);
            assertThat(got).contains("pretxnclose hook exited with status 1");
            assertThat(lines(got)).isTrue();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
