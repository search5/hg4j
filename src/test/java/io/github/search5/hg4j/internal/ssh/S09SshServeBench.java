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

import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.server.HgServerPolicy;
import io.github.search5.hg4j.server.HgSshServer;
import java.nio.file.Path;

/**
 * Measurement program (not a test; V15). It serves one SSH session read from standard input against one repository and
 * writes the response to standard output. Its input and output have the same shape as real hg's {@code hg -R path serve
 * --stdio}, so it can be compared using the same input generator and the same /usr/bin/time. Usage: {@code repository
 * path}.
 */
public final class S09SshServeBench {
    private S09SshServeBench() {}

    public static void main(String[] a) throws Exception {
        serve(a[0], System.in, System.out);
        System.out.flush();
    }

    /** Serves one session (used by tests that call it from a class loader without the servlet API). */
    public static void serve(String repo, java.io.InputStream in, java.io.OutputStream out) throws Exception {
        try (Hg hg = Hg.open(Path.of(repo), OpenOptions.defaults())) {
            HgSshServer.builder(hg, HgServerPolicy.builder().hooks(HgHooks.builder().build()).build()).build().handle(in, out, System.err, false);
        }
    }
}
