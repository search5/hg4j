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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.push.PushPolicy;
import java.util.function.Consumer;

/**
 * Application-side decisions for wire command handling. All fields are plain mutable settings, set before the server is used.
 *
 * <p>{@link #push} carries the read-only switch, the bookmarks excluded from exchange, the lock wait and the body size limit,
 * and applies unchanged to the write commands ({@code unbundle}, {@code pushkey}, {@code putlfile}). {@link #warn} receives one
 * server-log line, such as a skipped pull-bundle line; the line never contains a path inside the server.
 */
public final class WireOptions {
    /** The push policy; it also governs the write commands. */
    public PushPolicy push = new PushPolicy();
    /** Supplies the physical memory in bytes against which a pull bundle's {@code REQUIREDRAM} is compared; tests replace it. */
    public java.util.function.LongSupplier physicalMemory = io.github.search5.hg4j.internal.exchange.RequiredRam::physicalMemory;
    /** Receives a server-log line, for example about a skipped pull-bundle line. */
    public Consumer<String> warn = s -> { };
    /** Receives a skipped pull-bundle line (numbered from 1, reason one of {@code malformed}, {@code unknown-node}, {@code outside-hg}, {@code symlink-outside}, {@code missing}); called together with {@link #warn}. */
    public SkippedLine skippedLine = (line, reason) -> { };

    /** Receiver of a skipped manifest line. */
    @FunctionalInterface
    public interface SkippedLine {
        /**
         * Called for a manifest line that was skipped.
         *
         * @param line the line number, starting at 1
         * @param reason the reason keyword
         */
        void skipped(int line, String reason);
    }
}
