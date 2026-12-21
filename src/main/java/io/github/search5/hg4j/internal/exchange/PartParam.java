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
package io.github.search5.hg4j.internal.exchange;

import java.nio.charset.StandardCharsets;

/**
 * One part parameter: whether it came from the mandatory section, and the raw key and value bytes.
 *
 * @param mandatory {@code true} when the parameter is in the mandatory section
 * @param key the key bytes
 * @param value the value bytes, unprocessed
 */
public record PartParam(boolean mandatory, byte[] key, byte[] value) {
    /** Creates a mandatory parameter; the key is ASCII and the value is carried as UTF-8 bytes without further processing. */
    public static PartParam mandatory(String key, String value) {
        return new PartParam(true, key.getBytes(StandardCharsets.ISO_8859_1), value.getBytes(StandardCharsets.UTF_8));
    }

    /** Creates an advisory parameter; the value is carried as UTF-8 bytes. */
    public static PartParam advisory(String key, String value) {
        return new PartParam(false, key.getBytes(StandardCharsets.ISO_8859_1), value.getBytes(StandardCharsets.UTF_8));
    }
}
