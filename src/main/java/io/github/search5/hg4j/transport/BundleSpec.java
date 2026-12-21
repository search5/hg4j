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
package io.github.search5.hg4j.transport;

import io.github.search5.hg4j.errors.HgRejectedException;
import java.util.Map;

/**
 * A bundlespec value, for example {@code bzip2-v2} or {@code none-v3}. Immutable. It is the input of
 * {@code BundleCommand.setSpec}.
 *
 * @apiNote The default of {@code BundleCommand} is {@code bzip2-v2} ({@code bzip2-v1} for a repository without
 *     generaldelta). For text with compression only ({@code gzip}, {@code zstd}) the
 *     repository decides the version ({@link #version()} is 0): v2 if the repository uses generaldelta, otherwise v1.
 * @apiNote {@code streamv2} and {@code none-v2;stream=v2} are stream bundles ({@link #isStream()}). A version the
 *     repository cannot produce is raised or refused (LFS needs 03).
 * @apiNote An attribute {@code obsolescence=yes} is accepted here; {@code BundleCommand} writes the markers only when the evolution exchange is on, and refuses the attribute (and {@code setObsolescence(true)}) otherwise.
 */
public abstract class BundleSpec {

    /** Restricts subclassing to this library. */
    BundleSpec() {}

    /**
     * Parses the text.
     *
     * @param spec bundlespec text, for example {@code gzip-v2}
     * @return the parsed value
     * @throws HgRejectedException with kind {@code USAGE} for an unknown compression or version
     */
    public static BundleSpec parse(String spec) throws HgRejectedException {
        return BundleSpecImpl.parseSpec(spec);
    }

    /**
     * Creates a value from compression and version.
     *
     * @param compression the compression
     * @param version the version: 0 (the repository decides), 1, 2 or 3
     * @return the value
     * @throws IllegalArgumentException if the combination is invalid
     */
    public static BundleSpec of(BundleCompression compression, int version) {
        return BundleSpecImpl.ofParts(compression, version);
    }

    /**
     * Returns the compression.
     *
     * @return the compression
     */
    public abstract BundleCompression compression();

    /**
     * Returns the bundle version.
     *
     * @return 1, 2 or 3; 0 if the text has no version (the repository decides); 2 for a stream bundle
     */
    public abstract int version();

    /**
     * Tells whether this is a stream bundle ({@code streamv2}, {@code none-v2;stream=v2}).
     *
     * @apiNote For a stream bundle, {@code BundleCommand} cannot be given inputs that select changesets
     *     ({@code setRevisions}, {@code setBranches}, {@code setAll}, {@code setBase}, {@code setDestination},
     *     {@code setDestinationPath}, {@code setExact}).
     * @return {@code true} for a stream bundle
     */
    public abstract boolean isStream();

    /**
     * Returns the {@code ;key=value} attributes.
     *
     * @return an immutable copy; empty if none
     */
    public abstract Map<String, String> parameters();

    /**
     * Returns the canonical text, for example {@code gzip-v2}.
     *
     * @return the text
     */
    public abstract String asString();
}
