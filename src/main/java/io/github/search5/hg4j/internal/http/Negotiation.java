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
package io.github.search5.hg4j.internal.http;

import io.github.search5.hg4j.internal.compress.Bzip2OutputStream;
import io.github.search5.hg4j.internal.compress.ZstdCodec;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Negotiates the compression of a {@code stream} response.
 *
 * @implNote Without the {@code 0.2} media type word the answer is always zlib in {@code 0.1}. With {@code 0.2} the first
 *     server engine (in the server's order of preference) that the peer lists in {@code comp=} is used; the peer's own order is
 *     ignored. When the peer sent no {@code comp=} word it is assumed to accept {@code zlib} and {@code none}. If nothing matches
 *     the answer falls back to zlib in {@code 0.1}.
 */
public final class Negotiation {
    private static final Choice ZLIB_01 = new Choice("0.1", "zlib");

    private Negotiation() {}

    /**
     * The negotiated result.
     *
     * @param mediaType {@code 0.1} or {@code 0.2}
     * @param engine the compression: always {@code zlib} for {@code 0.1}; for {@code 0.2} one of {@code none}, {@code zlib},
     *     {@code zstd} and {@code bzip2}
     */
    public record Choice(String mediaType, String engine) {
        /**
         * Returns the {@code Content-Type} value.
         *
         * @return {@code application/mercurial-} followed by the media type
         */
        public String contentType() {
            return "application/mercurial-" + mediaType;
        }

        /**
         * Wraps the response stream with this compression.
         *
         * @param out the response stream
         * @param zlibLevel the zlib level; a value outside 0..9 selects the default level
         * @param zstdLevel the zstd level
         * @return the compressing stream; closing it finishes the compression and closes {@code out}. Do not close it when the
         *     response failed and must not be finished.
         * @throws IOException if the framing prefix cannot be written
         * @implNote For {@code 0.2} the engine name is written first, as one length byte and the name. The zlib deflater is
         *     released when the stream is closed.
         */
        public OutputStream open(OutputStream out, int zlibLevel, int zstdLevel) throws IOException {
            if (mediaType.equals("0.2")) {
                byte[] name = engine.getBytes(StandardCharsets.US_ASCII);
                out.write(name.length);
                out.write(name);
            }
            return switch (engine) {
                case "none" -> out;
                case "zlib" -> new DeflaterOutputStream(out, new Deflater(zlibLevel >= 0 && zlibLevel <= 9 ? zlibLevel : Deflater.DEFAULT_COMPRESSION), 16384) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            def.end();
                        }
                    }
                };
                case "zstd" -> ZstdCodec.DEFAULT.compressStream(out, zstdLevel);
                case "bzip2" -> new Bzip2OutputStream(out, 9);
                default -> throw new IllegalStateException("unknown engine " + engine);
            };
        }
    }

    /**
     * Chooses the compression.
     *
     * @param peerWords the capability words of the peer from {@code X-HgProto-N}
     * @param serverEngines the engines the server offers, in order of preference
     * @return the negotiated choice
     */
    public static Choice choose(Set<String> peerWords, List<String> serverEngines) {
        if (!peerWords.contains("0.2")) {
            return ZLIB_01;
        }
        List<String> peer = peerEngines(peerWords);
        for (String engine : serverEngines) {
            if (peer.contains(engine)) {
                return new Choice("0.2", engine);
            }
        }
        return ZLIB_01;
    }

    /**
     * Chooses the compression for {@code get_cached_bundle_inline}, which does not negotiate: {@code none} in {@code 0.2} when the peer knows it, zlib in {@code 0.1} otherwise.
     *
     * @param peerWords the capability words of the peer
     * @return the choice
     */
    public static Choice inline(Set<String> peerWords) {
        return peerWords.contains("0.2") ? new Choice("0.2", "none") : ZLIB_01;
    }

    /** The value of the {@code comp=} word; {@code zlib,none} when the word is absent, an empty list for an empty value. */
    private static List<String> peerEngines(Set<String> peerWords) {
        for (String w : peerWords) {
            if (w.startsWith("comp=")) {
                List<String> out = new ArrayList<>();
                for (String e : w.substring(5).split(",")) {
                    if (!e.isEmpty()) {
                        out.add(e);
                    }
                }
                return out;
            }
        }
        return List.of("zlib", "none");
    }

    /**
     * Splits the joined {@code X-HgProto-N} headers into words.
     *
     * @param joined the headers joined into one text
     * @return the words in order, without duplicates
     */
    public static Set<String> words(String joined) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : joined.split("\\s+")) {
            if (!w.isEmpty()) {
                out.add(w);
            }
        }
        return out;
    }
}
