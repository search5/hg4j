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

import org.jspecify.annotations.Nullable;

/**
 * Decisions on wire command names, for yona's metric tags and for read and write access decisions. It does not
 * open a repository and does not depend on configuration.
 *
 * @apiNote The write decision for a <b>whole request</b> (looking inside {@code batch}) is not made here but by
 *     {@code HgHttpServer.isWriteRequest}; using only {@link #requiresPush} would mistake a write inside
 *     {@code batch} for a read.
 */
public abstract class WireCommands {

    WireCommands() {}

    /**
     * Tells whether a command name is known.
     *
     * @apiNote Only the 25 documented names give {@code true}. The check is case sensitive, and leading or trailing
     *     whitespace or a line break gives {@code false}. A command that the server answers as "unknown" because of
     *     configuration also gives {@code true}. {@code null} is accepted and gives {@code false} without an
     *     exception.
     * @param command the command name, or {@code null}
     * @return {@code true} if the name is known
     */
    public static boolean isKnownCommand(@Nullable String command) {
        return io.github.search5.hg4j.internal.wire.WireNames.isKnown(command);
    }

    /**
     * Tells whether a command changes the repository.
     *
     * @apiNote Only {@code pushkey}, {@code unbundle} and {@code putlfile} give {@code true}; an unknown name gives
     *     {@code false}. {@code batch} gives {@code false}, and the write commands inside it are examined by
     *     {@code isWriteRequest}.
     * @param command the command name
     * @return {@code true} if the command is a write
     */
    public static boolean requiresPush(String command) {
        return io.github.search5.hg4j.internal.wire.WireNames.requiresPush(command);
    }
}
