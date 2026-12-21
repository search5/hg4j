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

import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.exchange.Bundle2Writer;
import io.github.search5.hg4j.internal.exchange.PartParam;
import io.github.search5.hg4j.internal.http.ServerFixture;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import vectors.SafeFiles;

/**
 * Write boundaries of the SSH error channel (S03 H-19a). The client splits what it reads at one time into lines and
 * prefixes each with {@code remote: }, so if a server write ends in the middle of a line, the line on screen is split.
 * Even when a hook writes a line in two parts with a pause in between, or the output crosses the chunk boundary of the
 * internal buffer, each write must end at a newline.
 */
@Timeout(120)
class SshErrorChannelLinesTest {
    /**
     * A line written in two parts with a pause, then lines that cross the chunk boundaries (256, 512, 1024, 2048 and
     * 4096 bytes), and a final piece without a newline.
     */
    private static final String HOOK = "printf 'err:push'; sleep 0.2; printf 'key-split\\n'; "
            + "i=0; while [ $i -lt 300 ]; do echo \"out:line-$i-abcdefghijklmnopqrstuvwxyz\"; i=$((i+1)); done; printf 'tail'";

    private static String expected() {
        StringBuilder b = new StringBuilder("err:pushkey-split\n");
        for (int i = 0; i < 300; i++) {
            b.append("out:line-").append(i).append("-abcdefghijklmnopqrstuvwxyz\n");
        }
        return b.append("tail").toString();
    }

    /** An output that records each write call separately. */
    private static final class Writes extends OutputStream {
        final List<String> writes = new ArrayList<>();

        @Override
        public void write(int b) {
            writes.add(String.valueOf((char) b));
        }

        @Override
        public void write(byte[] b, int off, int len) {
            writes.add(new String(b, off, len, StandardCharsets.ISO_8859_1));
        }
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static Writes serve(ServerFixture fx, String input) throws IOException {
        HgSshServer s = HgSshServer.builder(fx.hg, HgServerPolicy.defaults()).build();
        Writes err = new Writes();
        s.handle(new ByteArrayInputStream(b(input)), new ByteArrayOutputStream(), err, false);
        return err;
    }

    private static void assertWholeLines(Writes err) {
        String all = String.join("", err.writes);
        assertThat(all).contains(expected());
        for (int i = 0; i < err.writes.size() - 1; i++) {
            assertThat(err.writes.get(i)).as("write %d of %d", i, err.writes.size()).endsWith("\n");
        }
    }

    private static String push(boolean bundle2) throws Exception {
        Path dir = SafeFiles.newTempDir("errlines");
        try {
            TestHg.run(dir, "init", "src");
            Files.writeString(dir.resolve("src/b"), "b\n");
            TestHg.run(dir.resolve("src"), "add", "b");
            TestHg.run(dir.resolve("src"), "commit", "-m", "two", "-d", "1 0");
            TestHg.run(dir.resolve("src"), "bundle", "-q", "-t", "none-v1", "--base", "null", "../t.hg");
            byte[] body = Files.readAllBytes(dir.resolve("t.hg"));
            if (bundle2) {
                body = withReplycaps(java.util.Arrays.copyOfRange(body, 6, body.length));
            }
            return "unbundle\nheads 10\n666f726365" + body.length + "\n" + new String(body, StandardCharsets.ISO_8859_1) + "0\n";
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }

    /** The bundle2 push body the server receives: {@code replycaps} and a version 01 changegroup. */
    private static byte[] withReplycaps(byte[] changegroup) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (Bundle2Writer w = Bundle2Writer.create(b, Bundle2Writer.Compression.NONE)) {
            w.writePart("replycaps", List.of(), b("HG20\n"));
            w.writePart("CHANGEGROUP", List.of(PartParam.mandatory("version", "01")), changegroup);
            w.finish();
        }
        return b.toByteArray();
    }

    private static ServerFixture fixture(String hooks) throws Exception {
        return ServerFixture.of("W1-linear", ServerFixture.BASE_RC + "[hooks]\n" + hooks);
    }

    @Test
    void bundle2PushHookOutputIsWrittenInWholeLines() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        String input = push(true);
        try (ServerFixture fx = fixture("pretxnclose.x = " + HOOK + "\n")) {
            assertWholeLines(serve(fx, input));
        }
    }

    @Test
    void rejectedBundle2PushHookOutputIsWrittenInWholeLines() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        String input = push(true);
        try (ServerFixture fx = fixture("pretxnclose.x = " + HOOK + "; exit 1\n")) {
            assertWholeLines(serve(fx, input));
        }
    }

    @Test
    void bundle1PushHookOutputIsWrittenInWholeLines() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        String input = push(false);
        try (ServerFixture fx = fixture("pretxnchangegroup.x = " + HOOK + "\n")) {
            assertWholeLines(serve(fx, input));
        }
    }

    @Test
    void listkeysHookOutputIsWrittenInWholeLines() throws Exception {
        try (ServerFixture fx = fixture("prelistkeys.x = " + HOOK + "\n")) {
            assertWholeLines(serve(fx, "listkeys\nnamespace 9\nbookmarks"));
        }
    }

    @Test
    void pushkeyHookOutputIsWrittenInWholeLines() throws Exception {
        try (ServerFixture fx = fixture("prepushkey.x = " + HOOK + "; exit 1\n")) {
            assertWholeLines(serve(fx, "pushkey\nnamespace 9\nbookmarkskey 1\nbold 0\nnew 40\n" + "0".repeat(40)));
        }
    }

    /**
     * Screen of the real hg client: even when it reads each write piece of the server separately, no hook line is
     * split.
     */
    @Test
    void theRealClientShowsEveryHookLineWhole() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        Path work = SafeFiles.newTempDir("errclient");
        try (ServerFixture fx = fixture("pretxnclose.x = " + HOOK + "\n");
                SshBridge ssh = new SshBridge(fx.hg, Map.of(), work, true, HgServerPolicy.defaults()).pauseAfterErrorFlush(20)) {
            TestHg.run(work, "init", "client");
            Path client = work.resolve("client");
            Files.writeString(client.resolve("b"), "b\n");
            TestHg.run(client, "add", "b");
            TestHg.run(client, "commit", "-m", "two", "-d", "1 0");
            String screen = TestHg.run(client, "--config", "ui.ssh=" + ssh.uiSsh(), "push", "-f", "ssh://x@localhost/repo").out();
            assertThat(ssh.failures).isEmpty();
            for (String line : expected().split("\n")) {
                assertThat(screen).contains("remote: " + line);
            }
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    /** 9602: compares with an hg server how a single hook line longer than 64 KiB appears to the real hg client. */
    @Test
    void aVeryLongHookLineReachesTheRealClientAsFromAnHgServer() throws Exception {
        Assumptions.assumeTrue(TestHg.available());
        String hooks = "pretxnclose.x = head -c 200000 /dev/zero | tr '\\0' y; echo\n";
        Path work = SafeFiles.newTempDir("errlong");
        try (ServerFixture fx = fixture(hooks);
                SshBridge ssh = new SshBridge(fx.hg, Map.of(), work, true, HgServerPolicy.defaults())) {
            TestHg.run(work, "init", "client");
            Path client = work.resolve("client");
            Files.writeString(client.resolve("b"), "b\n");
            TestHg.run(client, "add", "b");
            TestHg.run(client, "commit", "-m", "two", "-d", "1 0");
            TestHg.run(work, "init", "plain");
            Files.writeString(work.resolve("plain/.hg/hgrc"), "[hooks]\n" + hooks);
            Path fakessh = work.resolve("fakessh");
            Files.writeString(fakessh, "#!/bin/sh\nfor a in \"$@\"; do last=\"$a\"; done\nexec sh -c \"$last\"\n");
            assertThat(fakessh.toFile().setExecutable(true)).isTrue();
            String theirs = TestHg.run(client, "--config", "ui.ssh=" + fakessh, "push", "-f", "ssh://x@localhost/" + work.resolve("plain")).out();
            String ours = TestHg.run(client, "--config", "ui.ssh=" + ssh.uiSsh(), "push", "-f", "ssh://x@localhost/repo").out();
            System.err.println("LONG hg=" + pieces(theirs) + " ours=" + pieces(ours));
            assertThat(total(ours)).isEqualTo(200000).isEqualTo(total(theirs));
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static List<Integer> pieces(String screen) {
        return screen.lines().filter(l -> l.startsWith("remote: y")).map(l -> l.length() - "remote: ".length()).toList();
    }

    private static int total(String screen) {
        return pieces(screen).stream().mapToInt(Integer::intValue).sum();
    }
}
