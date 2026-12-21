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
package io.github.search5.hg4j.internal.merge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.write.Landing;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * V20: compares the order and environment of the hooks a merge calls with a real hg on the same scene. A merge without a publish
 * choice must produce the same hook lines, as a whole, as hg's {@code merge} followed by one {@code commit} transaction. A merge with a publish choice is
 * two separate transactions in hg (commit, phase), so the test checks that the phase hooks of this server's single transaction equal
 * those of hg's second transaction (phase) minus the line for the new changeset (same order, same old and new phase, same PHASES_MOVED).
 * The transaction name (TXNNAME) differs (hg: commit for the first and phase for the second; here: commit only).
 */
class MergeHookPhaseHgTest {
    private static final HgUser USER = new HgUser("t <t@x>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
    private static final String SCRIPT = "echo \"$1 HG_NODE=$HG_NODE HG_PARENT1=$HG_PARENT1 HG_PARENT2=$HG_PARENT2 HG_TXNNAME=$HG_TXNNAME"
            + " HG_OLDPHASE=$HG_OLDPHASE HG_PHASE=$HG_PHASE HG_PHASES_MOVED=$HG_PHASES_MOVED\" >> .hg/hooklog\nexit 0\n";
    private static final String HOOKS = "[hooks]\npretxnopen = sh .hg/h.sh pretxnopen\npretxncommit = sh .hg/h.sh pretxncommit\n"
            + "pretxnclose = sh .hg/h.sh pretxnclose\ntxnclose = sh .hg/h.sh txnclose\npretxnclose-phase = sh .hg/h.sh pretxnclose-phase\n"
            + "txnclose-phase = sh .hg/h.sh txnclose-phase\n";

    private static String sh(Path dir, String script) throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "export HGRCPATH= HGUSER='t <t@x>' LC_ALL=C.UTF-8\n"
                + "hg() { (ulimit -v 4000000; command /usr/bin/hg \"$@\"); }\n" + script).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor()).as(out).isZero();
        return out.strip();
    }

    /** Revision 0 is base (not public), 1 left, 2 right; rightOpt is the option added when creating right (--secret), and config is the text written to .hg/hgrc. */
    private static Path build(Path work, String name, String rightOpt, String config) throws Exception {
        Path r = Files.createDirectories(work.resolve(name));
        sh(r, "hg init .\necho a > a; hg commit -Am base -d '0 0' >/dev/null\necho b > b; hg commit -Am left -d '0 0' >/dev/null\n"
                + "hg up -q 0; echo c > c; hg commit -Am right -d '0 0' " + rightOpt + " >/dev/null\n"
                + "printf '" + config + "' > .hg/hgrc\n" + "cat >> .hg/hgrc <<'X'\n" + HOOKS + "X\n");
        Files.writeString(r.resolve(".hg/h.sh"), SCRIPT);
        return r;
    }

    private static List<String> lines(Path r) throws Exception {
        Path f = r.resolve(".hg/hooklog");
        List<String> out = new ArrayList<>();
        if (Files.exists(f)) {
            for (String l : Files.readAllLines(f)) {
                out.add(l.replaceAll("HG_NODE=(\\S{8})\\S*", "HG_NODE=$1").replaceAll("HG_PARENT([12])=(\\S{8})\\S*", "P$1=$2"));
            }
        }
        return out;
    }

    private static String apiMerge(Path r, boolean publish) throws Exception {
        String p1 = sh(r, "hg log -r 1 -T '{node}'");
        String p2 = sh(r, "hg log -r 2 -T '{node}'");
        try (Hg hg = Hg.open(r, OpenOptions.defaults().environment(HgEnvironment.builder()
                .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin")).build())).includingSecret()) {
            var out = hg.merge().setP1(NodeId.fromHex(p1)).setP2(NodeId.fromHex(p2)).setUser(USER).setMessage("m").setDate(WHEN)
                    .setLanding(publish ? new Landing(null, null, true, null) : null).call();
            return ((io.github.search5.hg4j.model.MergeOutcome.Created) out).node().toHex();
        }
    }

    private static void sameAsHgCommit(Path work, String name, String rightOpt, String config) throws Exception {
        Path a = build(work, name + "-hg", rightOpt, config);
        sh(a, "hg up -q 1; hg merge -q 2; hg commit -m m -d '0 0' >/dev/null");
        Path b = build(work, name + "-api", rightOpt, config);
        String node = apiMerge(b, false);
        assertThat(node).startsWith(sh(a, "hg log -r tip -T '{node}'").substring(0, 8));
        List<String> want = lines(a);
        assertThat(want).as(name + " hg 훅 줄").isNotEmpty();
        assertThat(lines(b)).as(name).isEqualTo(want);
        assertThat(sh(b, "hg verify -q; echo rc=$?")).endsWith("rc=0");
        assertThat(sh(b, "hg log -T '{phase} '")).isEqualTo(sh(a, "hg log -T '{phase} '"));
    }

    @Test
    void 게시_선택이_없는_병합은_hg_commit_과_훅_줄이_같다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20hk");
        try {
            sameAsHgCommit(work, "draft", "", "");
            sameAsHgCommit(work, "p2secret", "--secret", "");
            sameAsHgCommit(work, "newsecret", "", "[phases]\\nnew-commit=secret\\n");
            sameAsHgCommit(work, "newpublic-draftparents", "", "[phases]\\nnew-commit=public\\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    private static void publishVsHgPhase(Path work, String name, String rightOpt, String config) throws Exception {
        Path a = build(work, name + "-hg", rightOpt, config);
        sh(a, "hg up -q 1; hg merge -q 2; hg commit -m m -d '0 0' >/dev/null; rm -f .hg/hooklog; hg phase -p -r tip >/dev/null");
        Path b = build(work, name + "-api", rightOpt, config);
        String node = apiMerge(b, true);
        String newShort = node.substring(0, 8);
        // hg's second transaction (phase) minus the phase line of the new changeset equals this server's phase hooks
        List<String> hgPhase = lines(a).stream().filter(l -> l.contains("-phase ")).filter(l -> !l.contains("HG_NODE=" + newShort)).toList();
        List<String> ours = lines(b).stream().filter(l -> l.contains("-phase ")).map(l -> l.replace("HG_TXNNAME=commit", "HG_TXNNAME=phase")).toList();
        assertThat(ours).as(name + " phase 훅").isEqualTo(hgPhase);
        assertThat(ours).as(name).isNotEmpty();
        // order: pretxnopen, pretxncommit, pretxnclose-phase..., pretxnclose, txnclose-phase..., txnclose
        List<String> names = lines(b).stream().map(l -> l.split(" ")[0]).toList();
        assertThat(names.get(0)).isEqualTo("pretxnopen");
        assertThat(names.get(1)).isEqualTo("pretxncommit");
        assertThat(names.get(names.size() - 1)).isEqualTo("txnclose");
        assertThat(names.indexOf("pretxnclose")).isGreaterThan(names.lastIndexOf("pretxnclose-phase"));
        assertThat(names.indexOf("txnclose-phase")).isGreaterThan(names.indexOf("pretxnclose"));
        // the new changeset ends up public, so there is no phase hook for it, and the resulting phases equal those after hg's second transaction
        assertThat(sh(b, "hg log -T '{rev}:{phase} '")).isEqualTo(sh(a, "hg log -T '{rev}:{phase} '"));
        assertThat(sh(b, "hg verify -q; echo rc=$?")).endsWith("rc=0");
        assertThat(lines(b).stream().filter(l -> l.startsWith("pretxnclose "))).allMatch(l -> l.contains("HG_PHASES_MOVED=1"));
    }

    @Test
    void 게시_선택이_낀_병합의_phase_훅은_hg_phase_트랜잭션에서_새_changeset_을_뺀_것이다() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")));
        Path work = SafeFiles.newTempDir("v20hp");
        try {
            publishVsHgPhase(work, "draft", "", "");
            publishVsHgPhase(work, "p2secret", "--secret", "");
            publishVsHgPhase(work, "newsecret", "", "[phases]\\nnew-commit=secret\\n");
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
