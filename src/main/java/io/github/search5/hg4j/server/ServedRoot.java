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
package io.github.search5.hg4j.server;

import io.github.search5.hg4j.api.Hg;
import java.nio.file.Path;

/** Gets the repository folder to serve. It does not depend on the servlet API, so an application that only uses the SSH server can work without servlet classes. */
final class ServedRoot {
    private ServedRoot() {}

    /** Display name given when the application opened the repository; events of the repository opened anew per request carry the same name. */
    static @org.jspecify.annotations.Nullable String displayName(Hg repository) {
        return repository.displayName();
    }

    /** The repository folder and environment come from the given {@code Hg}; request handling does not use that handle but opens the repository anew per request. */
    static Path of(Hg repository) {
        if (repository.scope().includesSecret() || repository.scope().includesHidden()) {
            throw new IllegalArgumentException("a handle that includes secret or hidden changesets cannot be served");
        }
        Path hgDir = repository.info().hgDir();
        Path root = hgDir == null ? null : hgDir.getParent();
        if (root == null) {
            throw new IllegalArgumentException("the repository is not open");
        }
        return root;
    }
}
