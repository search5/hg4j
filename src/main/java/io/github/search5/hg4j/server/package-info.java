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
/**
 * Server objects that serve a repository over HTTP (a servlet) and over SSH (stdio), their request policy, LFS
 * serving mode and wire command name helpers.
 *
 * <p>The request policy ({@link io.github.search5.hg4j.server.HgServerPolicy}) also holds the evolution exchange and topic
 * switches and the application callbacks {@link io.github.search5.hg4j.server.ObsMarkerPolicy} and
 * {@link io.github.search5.hg4j.server.PublishPolicy}, which answer with a {@link io.github.search5.hg4j.server.Decision}
 * and receive a {@link io.github.search5.hg4j.server.RequestContext}.
 *
 * <p>Everything in this package is non-null by default; places that accept or return {@code null} are marked
 * {@code @Nullable} ({@code org.jspecify}).
 */
@NullMarked
package io.github.search5.hg4j.server;

import org.jspecify.annotations.NullMarked;
