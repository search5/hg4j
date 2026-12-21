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
package io.github.search5.hg4j.api;

import io.github.search5.hg4j.HgCursor;
import io.github.search5.hg4j.internal.sig.LineStream;
import io.github.search5.hg4j.internal.sig.SigLineParser;
import io.github.search5.hg4j.model.SigFileKind;
import io.github.search5.hg4j.model.SigLine;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses the lines of {@code .hgsigs} or {@code .hg/localsigs} from text supplied by the caller.
 *
 * <p>No repository is opened and nothing is read or written. Signatures are not verified. The same input gives the same entries
 * as {@link SigLinesAtCommand} (the caller supplies the source name). The 64 KiB line limit and streaming behave the same way:
 * pass large input through the stream overload.
 */
public abstract class Signatures {

    Signatures() {}

    /**
     * Parses a byte array.
     *
     * @param content file content; empty input gives an empty list
     * @param kind line splitting rule of the file kind
     * @return the parsed lines
     */
    public static List<SigLine> parse(byte[] content, SigFileKind kind) {
        List<SigLine> out = new ArrayList<>();
        SigLineParser parser = new SigLineParser(kind, out::add);
        parser.write(content, 0, content.length);
        parser.finish();
        return out;
    }

    /**
     * Parses a stream line by line.
     *
     * @apiNote The stream must stay open while the cursor reads it; reading stops when the cursor is closed or exhausted. The
     * caller closes the stream. A read failure is reported by the cursor as the unchecked {@code HgCursorException}, whose
     * cause is an {@code HgRepositoryException(IO)} caused by the {@code IOException}; an unexpected programming error is not
     * wrapped and leaves as {@code HgInternalException}.
     *
     * @param content file content
     * @param kind line splitting rule of the file kind
     * @return a cursor over the parsed lines
     */
    public static HgCursor<SigLine> parse(InputStream content, SigFileKind kind) {
        LineStream lines = LineStream.of(content, kind);
        return ApiSupport.cursor(lines, lines::close);
    }
}
