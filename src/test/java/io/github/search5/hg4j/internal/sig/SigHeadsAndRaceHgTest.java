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
package io.github.search5.hg4j.internal.sig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.write.ParentSpec;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import io.github.search5.hg4j.model.SignatureEntry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Compares with real hg {@code sigs} the case where {@code .hgsigs} split by a lone {@code \r} differs from head to head, and the line numbers for {@code \r\r\n};
 * and checks that the repository stays intact when a signing commit in this JVM overlaps {@code hg sign} from another process.
 */
@Tag("serial")
class SigHeadsAndRaceHgTest {
    private static boolean tools() {
        return Files.isExecutable(Path.of("/usr/bin/gpg")) && Files.isExecutable(Path.of("/usr/bin/hg"));
    }

    private static String line(SigLab lab, Path home, String fpr, String node) throws Exception {
        return node + " 0 " + SigLab.b64(lab.detachSign(home, fpr, node, false));
    }

    @Test
    void headsAndLineNumbersFollowRealHg() throws Exception {
        assumeTrue(tools());
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "hd <hd@example.test>", "ed25519", "never");
            String l0 = line(lab, home, fpr, lab.node0);
            String l1 = line(lab, home, fpr, lab.node1);
            Path r = lab.newRepo("heads");
            Files.writeString(r.resolve(".hgsigs"), l0 + "\r\r\n" + l1 + "\r");
            lab.hgOut(r, null, "add", ".hgsigs");
            lab.hgOut(r, null, "commit", "-m", "s1", "-d", "1700000002 0");
            lab.hgOut(r, null, "update", "-r", "1");
            Files.writeString(r.resolve(".hgsigs"), l1 + "\r" + l0 + "\n");
            lab.hgOut(r, null, "add", ".hgsigs");
            lab.hgOut(r, null, "commit", "-m", "s2", "-d", "1700000003 0");

            // a notice while the key is unknown carries hg's origin and line number
            Pattern note = Pattern.compile("(?m)^(\\.hgsigs\\|[0-9a-f]+):(\\d+) Unknown key ID");
            Matcher m = note.matcher(lab.hgSigs(r, lab.newHome()).out());
            List<String> theirs = new ArrayList<>();
            while (m.find()) {
                theirs.add(m.group(1) + ":" + m.group(2));
            }
            List<String> ours = lab.lib(r, Instant.now(), List.of()).stream()
                    .map(e -> ".hgsigs|" + e.source().filelogNode12() + ":" + e.line()).toList();
            assertThat(theirs).hasSize(4);
            assertThat(ours).containsExactlyElementsOf(theirs);

            List<SignatureEntry> known = lab.lib(r, Instant.now(), List.of(lab.exportPub(home, fpr)));
            assertThat(SigLab.valid(known)).isEqualTo(4);
            Path keys = lab.newHome();
            lab.importKeys(keys, lab.exportPub(home, fpr));
            assertThat(lab.hgSigs(r, keys).valid()).isEqualTo(4); // hg's list also gives the lines of each head
        }
    }

    @Test
    void aLoneCarriageReturnInsideALineNamesTheFragments() {
        String n = "0123456789abcdef0123456789abcdef01234567";
        List<String> states = new ArrayList<>();
        for (String text : List.of(n + " 0\r AQID\n", n.substring(0, 20) + "\r" + n.substring(20) + " 0 AQID\n", n + " 0 AQ\rID\n")) {
            List<SigLine> out = new ArrayList<>();
            SigLineParser p = new SigLineParser(SigFileKind.HGSIGS, out::add);
            byte[] b = text.getBytes(StandardCharsets.US_ASCII);
            p.write(b, 0, b.length);
            p.finish();
            states.add(String.join(",", out.stream().map(x -> x.line() + ":" + x.state()).toList()));
        }
        assertThat(states).containsExactly("1:TOO_FEW_FIELDS,2:TOO_FEW_FIELDS", "1:TOO_FEW_FIELDS,2:BAD_NODE_FIELD",
                "1:BAD_BASE64,2:TOO_FEW_FIELDS");
    }

    @Test
    void signingHereWhileHgSignsKeepsTheRepositoryIntact() throws Exception {
        assumeTrue(tools());
        try (SigLab lab = new SigLab()) {
            Path home = lab.newHome();
            String fpr = lab.genKey(home, "race <race@example.test>", "ed25519", "never");
            Path r = lab.newRepo("race");
            String n1 = lab.hgOut(r, null, "log", "-r", "1", "-T", "{node}").strip();
            byte[] mine = lab.detachSign(home, fpr, n1, false);
            int rounds = 6;
            List<String> failures = Collections.synchronizedList(new ArrayList<>());
            Thread theirs = new Thread(() -> {
                try {
                    for (int i = 0; i < rounds; i++) {
                        var res = lab.runFull(r, lab.env(home), null, "/usr/bin/hg", "sign", "-k", fpr, "-u", "h", "-d",
                                (1700000100 + i) + " 0", "-m", "hg " + i, n1);
                        if (res.rc() != 0) {
                            failures.add(res.err());
                        }
                    }
                } catch (Exception e) {
                    failures.add(e.toString());
                }
            });
            theirs.start();
            try (Hg hg = Hg.open(r)) {
                for (int i = 0; i < rounds; i++) {
                    hg.sign().setParent(new ParentSpec.Node(NodeId.fromHex(n1))).setTargets(List.of(NodeId.fromHex(n1)))
                            .setSignatures(List.of(mine)).setUser(new HgUser("j"))
                            .setDate(OffsetDateTime.ofInstant(Instant.ofEpochSecond(1700000200 + i), ZoneOffset.UTC)).call();
                }
            }
            theirs.join();
            assertThat(failures).isEmpty();
            assertThat(lab.hgOut(r, null, "verify", "-q")).isEmpty();
            assertThat(lab.hgOut(r, null, "log", "-r", "all()", "-T", "x")).hasSize(2 + 2 * rounds);
        }
    }
}
