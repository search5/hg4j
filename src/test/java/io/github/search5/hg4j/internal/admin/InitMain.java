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
package io.github.search5.hg4j.internal.admin;

import java.nio.file.Path;

/** Entry point of a separate JVM that a test starts under a chosen umask; it runs {@code init} with the default configuration. */
public final class InitMain {
    private InitMain() {}

    public static void main(String[] args) throws Exception {
        RepoInit.create(Path.of(args[0]), RepoInit.specFrom(new io.github.search5.hg4j.internal.config.EffectiveConfig(
                new io.github.search5.hg4j.internal.config.ConfigSet(), java.util.Map.of())));
    }
}
