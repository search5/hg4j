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
package io.github.search5.hg4j.dockerenv;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Equality of {@code [paths]} aliases between an address that spells the default port and an address that contains a password. Pulls a
 * diverged bookmark from {@code hg serve -p 80} in a container and checks that the host's hg 7.2 and this library choose the same
 * suffixed name.
 */
@Tag("serial")
class Port80AliasDockerTest {
    @Test
    void divergentBookmarkSuffixFollowsTheSameAliasRuleAsHg() throws Exception {
        DockerEnv.assume();
        Path work = DockerEnv.workDir("port80");
        try (DockerEnv.Box box = new DockerEnv.Box(EtcConfigDockerTest.IMAGE, List.of(), "sh", "-c",
                "export HGUSER=t; hg init /tmp/r && cd /tmp/r && echo a > a && hg ci -qAm one && hg bookmark -i x && exec hg serve -p 80 -a 0.0.0.0")) {
            String ip = box.ip();
            Path base = work.resolve("base");
            for (int i = 0; i < 100 && DockerEnv.hg(work, "clone", "http://" + ip + "/", base.toString()).code() != 0; i++) {
                Thread.sleep(200);
            }
            EnvRepos.hg(work, "-R", base.toString(), "update", "x");
            EnvRepos.commit(work, base, "mine", 10, 1);
            box.sh("export HGUSER=t; cd /tmp/r && hg update -q x && echo b > b && hg ci -qAm theirs");
            String plain = "http://" + ip + "/";
            String port = "http://" + ip + ":80/";
            String secret = "http://u:s3cret@" + ip + "/";
            List<String[]> cases = List.of(new String[] {plain, plain}, new String[] {plain, port}, new String[] {port, plain},
                    new String[] {port, port}, new String[] {port, "http://" + ip + ":80"}, new String[] {plain, "http://" + ip},
                    new String[] {secret, secret}, new String[] {secret, "http://u:other@" + ip + "/"}, new String[] {plain, secret},
                    new String[] {secret, plain}, new String[] {"http://u@" + ip + "/", secret});
            List<String> diffs = new ArrayList<>();
            int n = 0;
            for (String[] c : cases) {
                String rc = "[paths]\nup = " + c[0] + "\n";
                Path theirs = copy(base, work.resolve("h" + n), rc);
                Path ours = copy(base, work.resolve("o" + n), rc);
                n++;
                DockerEnv.Run r = DockerEnv.hg(work, "-R", theirs.toString(), "pull", c[1]);
                var env = HgEnvironment.builder().addressPolicy(AddressPolicy.builder().allow(ip).build()).build();
                String error = "";
                try (Hg hg = Hg.open(ours, OpenOptions.defaults().environment(env))) {
                    var result = hg.pull().setSource(c[1]).call();
                    assertThat(result.toString()).doesNotContain("s3cret");
                } catch (io.github.search5.hg4j.errors.HgException e) {
                    error = e.kind() + " " + e.getMessage();
                    assertThat(error).doesNotContain("s3cret");
                }
                String a = Files.readString(theirs.resolve(".hg/bookmarks"));
                String b = Files.readString(ours.resolve(".hg/bookmarks"));
                String line = "alias=" + c[0] + " source=" + c[1] + " hg=" + names(a) + " (rc " + r.code() + ") ours=" + names(b) + " " + error;
                System.out.println("ALIAS " + line);
                if (!a.equals(b)) {
                    diffs.add(line);
                }
            }
            assertThat(diffs).isEmpty();
        } finally {
            DockerEnv.delete(work);
        }
    }

    private static List<String> names(String bookmarks) {
        return bookmarks.lines().map(l -> l.substring(l.indexOf(' ') + 1)).toList();
    }

    private static Path copy(Path from, Path to, String hgrc) throws Exception {
        DockerEnv.ok(DockerEnv.run(60, "cp", "-a", from.toString(), to.toString()));
        Files.writeString(to.resolve(".hg/hgrc"), hgrc);
        return to;
    }
}
