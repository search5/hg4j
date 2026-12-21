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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vectors.Hex;
import vectors.Json;

/** The bundle2 capabilities text (S04 section 4, E-18 to E-20): the 22 reference caps cases (10 decode, 12 encode) and implementation tests. */
class Bundle2CapsTest {
    private static String latin(String hex) {
        return new String(Hex.decode(hex), StandardCharsets.ISO_8859_1);
    }

    @Test
    void encodeMatchesVectors() throws IOException {
        Map<String, Object> caps = S04Vectors.map("caps");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(caps.get("encode"))) {
            List<Object> pair = Json.list(o);
            Map<String, List<String>> in = new LinkedHashMap<>();
            for (Object kv : Json.list(pair.get(0))) {
                List<Object> e = Json.list(kv);
                List<String> vals = new ArrayList<>();
                for (Object v : Json.list(e.get(1))) {
                    vals.add(latin(Json.str(v)));
                }
                in.put(latin(Json.str(e.get(0))), vals);
            }
            total++;
            String want = latin(Json.str(pair.get(1)));
            String got = Bundle2Caps.encode(in);
            if (!want.equals(got)) {
                failures.add("want " + want + " got " + got);
            }
        }
        System.out.println("S04 caps encode: " + (total - failures.size()) + " / " + total);
        assertThat(failures).isEmpty();
    }

    @Test
    void decodeMatchesVectors() throws IOException {
        Map<String, Object> caps = S04Vectors.map("caps");
        List<String> failures = new ArrayList<>();
        int total = 0;
        for (Object o : Json.list(caps.get("decode"))) {
            List<Object> pair = Json.list(o);
            Map<String, List<String>> want = new LinkedHashMap<>();
            for (Object kv : Json.list(pair.get(1))) {
                List<Object> e = Json.list(kv);
                List<String> vals = new ArrayList<>();
                for (Object v : Json.list(e.get(1))) {
                    vals.add(latin(Json.str(v)));
                }
                want.put(latin(Json.str(e.get(0))), vals);
            }
            total++;
            Map<String, List<String>> got = Bundle2Caps.decode(latin(Json.str(pair.get(0))));
            if (!want.equals(got) || !new ArrayList<>(want.keySet()).equals(new ArrayList<>(got.keySet()))) {
                failures.add("in " + latin(Json.str(pair.get(0))) + " want " + want + " got " + got);
            }
        }
        System.out.println("S04 caps decode: " + (total - failures.size()) + " / " + total);
        assertThat(failures).isEmpty();
    }

    @Test
    void roundTripOfServerAdvertisement() {
        Map<String, List<String>> caps = new LinkedHashMap<>();
        caps.put("HG20", List.of());
        caps.put("bookmarks", List.of());
        caps.put("changegroup", List.of("01", "02", "03"));
        caps.put("error", List.of("abort", "unsupportedcontent", "pushraced", "pushkey"));
        caps.put("stream", List.of("v2"));
        String text = Bundle2Caps.encode(caps);
        assertThat(text).isEqualTo("HG20\nbookmarks\nchangegroup=01,02,03\nerror=abort,unsupportedcontent,pushraced,pushkey\nstream=v2");
        assertThat(Bundle2Caps.decode(text)).isEqualTo(caps);
    }

    @Test
    void wireAdvertisementQuotesTheWholeTextOnceMore() {
        // E-20: in bundle2=TEXT the whole text is URL-quoted once more (newline %0A, = %3D, comma %2C)
        String text = "HG20\nchangegroup=01,02";
        String quoted = new String(UrlQuote.quote(text.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
        assertThat(quoted).isEqualTo("HG20%0Achangegroup%3D01%2C02");
        assertThat(new String(UrlQuote.unquote(quoted.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1))
                .isEqualTo(text);
    }

    @Test
    void realServerAdvertisementsRoundTrip() throws IOException {
        // taking the bundle2= word from the advertisements of both hg builds, decoding it once and encoding it again gives the same text (E-18, E-20)
        int seen = 0;
        for (Map.Entry<String, Object> e : S04Vectors.map("servercaps").entrySet()) {
            for (String word : Json.str(e.getValue()).split(" ")) {
                if (word.startsWith("bundle2=")) {
                    seen++;
                    String text = new String(UrlQuote.unquote(word.substring(8).getBytes(StandardCharsets.ISO_8859_1)),
                            StandardCharsets.ISO_8859_1);
                    Map<String, List<String>> caps = Bundle2Caps.decode(text);
                    assertThat(caps).containsKeys("HG20", "changegroup", "error");
                    assertThat(Bundle2Caps.encode(caps)).as(e.getKey()).isEqualTo(text);
                    String again = new String(UrlQuote.quote(text.getBytes(StandardCharsets.ISO_8859_1)), StandardCharsets.ISO_8859_1);
                    assertThat(again).as(e.getKey()).isEqualTo(word.substring(8));
                }
            }
        }
        assertThat(seen).isEqualTo(15);
    }
}
