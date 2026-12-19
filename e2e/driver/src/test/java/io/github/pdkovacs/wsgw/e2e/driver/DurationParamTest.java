package io.github.pdkovacs.wsgw.e2e.driver;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DurationParamTest {

    @ParameterizedTest
    @CsvSource({"30s,PT30S", "5m,PT5M", "1h30m,PT1H30M", "1.5s,PT1.5S", "250ms,PT0.25S", "PT2M,PT2M", "P1DT2H,PT26H"})
    void parsesGoAndIsoStyles(String input, String expectedIso) {
        assertThat(DurationParam.parse(input)).isEqualTo(Duration.parse(expectedIso));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "5", "soon", "5x", "m5", "1h 30m"})
    void rejectsOthers(String input) {
        assertThatThrownBy(() -> DurationParam.parse(input)).isInstanceOf(IllegalArgumentException.class);
    }
}
