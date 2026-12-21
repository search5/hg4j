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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * {@code /etc/mercurial} (S03 C-2): places files in the container's {@code /etc/mercurial} and compares the values read by hg 7.2 in
 * the same container with those read by this library. The image is under {@code src/test/resources/dockerenv}.
 */
@Tag("serial")
class EtcConfigDockerTest {
    static final String IMAGE = "hg4j-env-hg72:1";
    private static final String KEYS = "env.a env.b env.c env.d env.e env.f env.g";

    @Test
    void systemFilesAreReadInTheSameOrderAsHg() throws Exception {
        DockerEnv.assume();
        try (DockerEnv.Box box = new DockerEnv.Box(IMAGE, new ArrayList<>(DockerEnv.cpMount()))) {
            box.sh("mkdir -p /etc/mercurial/hgrc.d/sub.rc && cd /etc/mercurial && printf '[env]\\na = hgrc\\nb = hgrc\\nc = hgrc\\nd = hgrc\\n' > hgrc"
                    + " && printf '[env]\\nb = B\\n' > hgrc.d/B.rc && printf '[env]\\nb = a\\nc = a\\n' > hgrc.d/a.rc"
                    + " && printf '[env]\\ne = notrc\\n' > hgrc.d/x.conf && printf '[env]\\nf = deep\\n' > hgrc.d/sub.rc/deep.rc"
                    + " && printf '[env]\\ng = hidden\\n' > hgrc.d/.h.rc"
                    + " && printf '[env]\\nd = user\\n' > /home/hg/.hgrc && chown hg /home/hg/.hgrc && hg init /srv/r && chown -R hg /srv/r");
            for (String env : List.of("HOME=/home/hg", "HOME=/home/hg HGRCPATH=")) {
                String want = DockerEnv.ok(box.exec("hg", hgScript(env))).out();
                String got = DockerEnv.ok(box.exec("hg", env + " " + DockerEnv.probe("config /srv/r " + KEYS))).out();
                System.out.println("ETC [" + env + "] hg:\n" + want);
                assertThat(got).as(env).isEqualTo(want);
            }
        }
    }

    private static String hgScript(String env) {
        return "for k in " + KEYS + "; do printf '%s=' $k; " + env + " hg -R /srv/r config $k 2>/dev/null || echo '<unset>'; done";
    }
}
