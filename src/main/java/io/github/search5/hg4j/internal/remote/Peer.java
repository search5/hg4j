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
package io.github.search5.hg4j.internal.remote;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/**
 * One connection to a remote wire peer (HTTP or SSH): sends one command and receives its answer.
 *
 * @implNote Only read commands are sent; nothing is ever written to the remote. A peer must be closed.
 */
interface Peer extends Closeable {
    /** Advertised capability words: the answer of {@code capabilities} split at spaces, with {@code name=value} entries split into name and value. */
    Map<String, String> capabilities();

    /** Whether the remote advertises the capability {@code word}. */
    default boolean has(String word) {
        return capabilities().containsKey(word);
    }

    /**
     * Sends a command and returns its text answer.
     *
     * @param cmd command name
     * @param args command arguments
     * @param max upper bound on the answer length
     * @return the answer bytes
     * @throws IOException on a transport failure; {@code LIMIT_EXCEEDED} if the answer is longer than {@code max}, measured
     *     after decompression
     */
    byte[] call(String cmd, Map<String, byte[]> args, long max) throws IOException;

    /**
     * Opens a streamed answer ({@code getbundle}, {@code changegroup}, {@code changegroupsubset},
     * {@code get_cached_bundle_inline}).
     *
     * @param cmd command name
     * @param args command arguments
     * @return the answer stream; HTTP returns it with the transfer compression already removed. Closing it stops reading from
     *     the connection.
     * @throws IOException on a transport failure
     */
    InputStream stream(String cmd, Map<String, byte[]> args) throws IOException;

    /** Opens an uncompressed streamed answer ({@code stream_out}, {@code getlfile}); parameters as for {@link #stream}. */
    InputStream rawStream(String cmd, Map<String, byte[]> args) throws IOException;

    /** Human-readable summary of this connection for error messages; contains no credentials. */
    String describe();

    /** Tail of the remote's standard error (SSH only); empty text otherwise. */
    default String remoteDiagnostics() {
        return "";
    }

    /** Called on success: collects and reports the remaining text from the remote (SSH only). Does not fail. */
    default void finish() {}

    @Override
    void close();

    /** Counts received bytes against the total receive limit. */

    interface Counter {
        /**
         * Adds {@code n} received bytes.
         *
         * @param n number of bytes just received
         * @throws IOException with kind {@code LIMIT_EXCEEDED} if the total limit is exceeded
         */
        void add(long n) throws IOException;
    }

}
