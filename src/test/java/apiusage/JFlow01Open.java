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
package apiusage;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgLimits;
import io.github.search5.hg4j.HgScope;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.errors.HgRepositoryException;
import io.github.search5.hg4j.model.ConfigureResult;
import io.github.search5.hg4j.model.RepositoryInfo;
import io.github.search5.hg4j.HgConfig;
import io.github.search5.hg4j.repo.ServerFeatures;
import java.nio.file.Path;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/** Flow 1: building an environment, opening and closing a repository (try-with-resources), initialization, and configuration. */
public final class JFlow01Open {
    private JFlow01Open() {}

    static final HgEnvironment ENV = HgEnvironment.builder()
            .bookmarkExclusion(name -> name.startsWith("yona/"))
            .limits(HgLimits.builder().lockTimeout(Duration.ofSeconds(30)).build())
            .build();

    static Hg open(Path dir, String owner, String name) throws HgRepositoryException {
        return Hg.open(dir, OpenOptions.defaults().environment(ENV).displayName(owner + "/" + name));
    }

    static void withSecret(Path dir) throws HgException {
        try (Hg hg = Hg.open(dir, OpenOptions.defaults().environment(ENV).scope(HgScope.INCLUDING_SECRET))) {
            if (!hg.scope().includesSecret()) throw new IllegalStateException();
        }
        try (Hg base = open(dir, "o", "n"); Hg s = base.includingSecret()) {
            s.tip().call();
        }
    }

    static boolean isValid(Path dir) {
        return Hg.inspect(dir, ENV).status() == RepositoryInfo.Status.VALID;
    }

    static void init(Path dir) throws HgException {
        try (Hg created = Hg.init().setDirectory(dir)
                .setInitialConfiguration(ServerFeatures.builder().lfs(true).build())
                .call()) {
            created.tip();
        }
    }

    static @Nullable NodeId tip(Path dir) throws HgException {
        try (Hg hg = open(dir, "o", "n")) {
            NodeId t = hg.tip().call();
            return t.isZero() ? null : t;
        }
    }

    static void configure(Path dir) throws HgException {
        try (Hg hg = open(dir, "o", "n")) {
            ConfigureResult r = hg.configure()
                    .setServerFeatures(ServerFeatures.builder().lfs(true).publishing(false).build())
                    .setValue("lfs", "url", "null://")
                    .unsetValue("ui", "foo")
                    .call();
            System.out.println(r.changedKeys());
            HgConfig c = hg.config();
            String v = c.get("ui", "username");
            boolean b = c.getBoolean("lfs", "disableusercache", false);
            System.out.println(v + " " + b + " " + c.getList("a", "b"));
        }
    }
}
