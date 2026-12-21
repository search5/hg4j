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
package io.github.search5.hg4j.internal.common;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.util.Locale;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;

/**
 * Decodes stored bytes to text.
 *
 * <p>If the whole value is valid UTF-8 it is decoded as UTF-8; otherwise the whole value is decoded with the character
 * set of {@code ui.fallbackencoding} (default ISO-8859-1), and if that fails too, as ISO-8859-1. Single bytes are never
 * replaced with U+FFFD.
 *
 * @implNote Decoding is strict (malformed or unmappable input is an error that triggers the next candidate), so a value is
 *     never decoded partly with one character set and partly with another.
 */
public final class TextDecoding {
    private TextDecoding() {}

    /**
     * Resolves the fallback character set from the configured value.
     *
     * @param configured value of {@code ui.fallbackencoding}, or {@code null}
     * @param warning receives one line if the name is unknown; the configured value is not included in it
     * @return the character set, ISO-8859-1 if unset or unknown (an unknown name is not an error)
     */
    public static Charset fallbackCharset(@Nullable String configured, Consumer<String> warning) {
        if (configured == null || configured.isBlank()) {
            return StandardCharsets.ISO_8859_1;
        }
        Charset cs = lookup(configured);
        if (cs == null) {
            warning.accept("ui.fallbackencoding names an unknown character set; using iso-8859-1");
            return StandardCharsets.ISO_8859_1;
        }
        return cs;
    }

    /** Finds a character set by name, including Python-style names such as {@code latin-1}; returns {@code null} if unknown. */
    static @Nullable Charset lookup(String configured) {
        String name = configured.strip().toLowerCase(Locale.ROOT);
        switch (name) {
            case "latin-1", "latin1", "l1", "iso8859-1", "iso-8859-1", "iso_8859_1", "iso-8859_1" -> {
                return StandardCharsets.ISO_8859_1;
            }
            case "ascii", "us-ascii" -> {
                return StandardCharsets.US_ASCII;
            }
            case "utf8", "utf-8" -> {
                return StandardCharsets.UTF_8;
            }
            default -> { /* fall through to the names Java knows */ }
        }
        for (String candidate : new String[] {name, name.replace('_', '-')}) {
            try {
                return Charset.forName(candidate);
            } catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
                // try the next candidate
            }
        }
        return null;
    }

    /**
     * Decodes one stored text value (user, description, branch, bookmark, tag name, or a whole file path).
     *
     * @param bytes stored bytes
     * @param fallback character set to try when the bytes are not UTF-8
     * @return the decoded text
     */
    public static String decode(byte[] bytes, Charset fallback) {
        String s = strict(bytes, StandardCharsets.UTF_8);
        if (s != null) {
            return s;
        }
        s = strict(bytes, fallback);
        if (s != null) {
            return s;
        }
        return new String(bytes, StandardCharsets.ISO_8859_1);
    }

    private static @Nullable String strict(byte[] bytes, Charset cs) {
        try {
            return cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
