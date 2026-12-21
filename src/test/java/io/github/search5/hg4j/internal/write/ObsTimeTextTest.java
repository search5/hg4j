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
package io.github.search5.hg4j.internal.write;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** S17 CK-2: the time text of a version 0 date follows the {@code repr} of a Python float, also at the edges. */
class ObsTimeTextTest {
    @Test
    void ordinaryValues() {
        assertThat(ObsMarkerCodec.timeText(1000000000.0)).isEqualTo("1000000000.0");
        assertThat(ObsMarkerCodec.timeText(1797106652.930098)).isEqualTo("1797106652.930098");
        assertThat(ObsMarkerCodec.timeText(0.5)).isEqualTo("0.5");
        assertThat(ObsMarkerCodec.timeText(0.0)).isEqualTo("0.0");
        assertThat(ObsMarkerCodec.timeText(-0.0)).isEqualTo("-0.0");
        assertThat(ObsMarkerCodec.timeText(-1.5)).isEqualTo("-1.5");
        assertThat(ObsMarkerCodec.timeText(100.0)).isEqualTo("100.0");
    }

    @Test
    void edgesOfThePlainNotation() {
        assertThat(ObsMarkerCodec.timeText(9999999999999998.0)).isEqualTo("9999999999999998.0");
        assertThat(ObsMarkerCodec.timeText(1e15)).isEqualTo("1000000000000000.0");
        assertThat(ObsMarkerCodec.timeText(1e16)).isEqualTo("1e+16");
        assertThat(ObsMarkerCodec.timeText(1.5e16)).isEqualTo("1.5e+16");
        assertThat(ObsMarkerCodec.timeText(1.2345e20)).isEqualTo("1.2345e+20");
        assertThat(ObsMarkerCodec.timeText(1e100)).isEqualTo("1e+100");
        assertThat(ObsMarkerCodec.timeText(0.0001)).isEqualTo("0.0001");
        assertThat(ObsMarkerCodec.timeText(0.00012)).isEqualTo("0.00012");
        assertThat(ObsMarkerCodec.timeText(0.00001)).isEqualTo("1e-05");
        assertThat(ObsMarkerCodec.timeText(1.5e-5)).isEqualTo("1.5e-05");
        assertThat(ObsMarkerCodec.timeText(1e-100)).isEqualTo("1e-100");
        assertThat(ObsMarkerCodec.timeText(-1e16)).isEqualTo("-1e+16");
        assertThat(ObsMarkerCodec.timeText(Double.NaN)).isEqualTo("nan");
        assertThat(ObsMarkerCodec.timeText(Double.NEGATIVE_INFINITY)).isEqualTo("-inf");
    }
}
