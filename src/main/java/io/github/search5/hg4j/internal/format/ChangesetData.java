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
package io.github.search5.hg4j.internal.format;

import java.util.List;

/**
 * A parsed changelog entry. Byte fields are kept as raw bytes.
 *
 * @param manifest the manifest node as 40 hexadecimal characters
 * @param user the user line as raw bytes
 * @param time the commit time in seconds since the epoch
 * @param tz the timezone offset in seconds, as stored
 * @param extra the stored extra items only; when there is no {@code branch} item, the caller knows the default branch
 * @param files the changed files, as raw path bytes
 * @param description the description as raw bytes
 * @apiNote The record holds arrays and lists directly and does not copy them; its {@code equals} compares arrays by
 *     reference.
 */
public record ChangesetData(String manifest, byte[] user, long time, int tz, List<ExtraEntry> extra,
        List<byte[]> files, byte[] description) {}
