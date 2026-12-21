package io.github.pdkovacs.wsgw.unit;

import io.github.pdkovacs.wsgw.Configuration;
import io.github.pdkovacs.wsgw.config.Env;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigurationRelayBufferSizeTest {

    private static Configuration fromEnv(Map<String, String> extra) {
        var vars = new HashMap<>(Map.of("WSGW_APP_BASE_URL", "http://app:8080"));
        vars.putAll(extra);
        return Configuration.fromEnv(Env.of(vars::get));
    }

    @Test
    void defaultsTo1024() {
        assertThat(new Configuration().getAppwardDispatcherQueueSize()).isEqualTo(1024);
        assertThat(fromEnv(Map.of()).getAppwardDispatcherQueueSize()).isEqualTo(1024);
    }

    @Test
    void envVarOverrides() {
        assertThat(fromEnv(Map.of("WSGW_APPWARD_DISPATCHER_QUEUE_SIZE", "20")).getAppwardDispatcherQueueSize())
                .isEqualTo(20);
    }
}
