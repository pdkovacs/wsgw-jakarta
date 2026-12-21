package io.github.pdkovacs.wsgw.integration;

import io.github.pdkovacs.wsgw.Configuration;
import io.github.pdkovacs.wsgw.Wsgw;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.catalina.LifecycleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.BindException;
import java.net.ServerSocket;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class StartupIT {

    // Left to itself, Tomcat only logs a port it can't bind, and the gateway runs on without accepting anything
    @Test
    void startOnTakenPortThrows(@TempDir Path tempDir) throws Exception {
        try (var taken = new ServerSocket(0)) {
            var config = new Configuration();
            config.setAppBaseUrl("http://localhost:1"); // never called: the gateway doesn't get that far
            config.setBaseDir(tempDir.resolve("wsgw"));
            config.setServerPort(taken.getLocalPort());
            var wsgw = new Wsgw(config, new SimpleMeterRegistry());

            assertThatThrownBy(wsgw::start)
                    .isInstanceOf(LifecycleException.class)
                    .hasRootCauseInstanceOf(BindException.class);
        }
    }
}
