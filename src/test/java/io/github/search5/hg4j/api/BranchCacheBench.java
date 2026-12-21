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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.internal.http.MiniContainer;
import io.github.search5.hg4j.server.HgHttpServer;
import io.github.search5.hg4j.server.HgServerPolicy;
import java.nio.file.Path;

/**
 * Server for re-measuring the branch cache, not a test (BMCACHE). Opens a repository, starts an HTTP server that accepts pushes, prints one line {@code PORT n}, and waits until
 * standard input is closed. Request timing is measured from outside with curl, and pushes are made with a real hg. Usage: {@code BranchCacheBench REPO}.
 */
public final class BranchCacheBench {
    private BranchCacheBench() {}

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        try (Hg hg = Hg.open(Path.of(a[0]))) {
            HgServerPolicy policy = HgServerPolicy.builder().build();
            try (MiniContainer c = new MiniContainer((req, res) -> HgHttpServer.builder(hg, policy).enforceWebPermissions(false)
                    .remoteUser(r -> "bench").readOnlyResolver(r -> false).build().service(req, res))) {
                System.out.println("PORT " + c.port() + " start_ms=" + (System.nanoTime() - t0) / 1_000_000);
                System.out.flush();
                System.in.readAllBytes();
            }
        }
    }
}
