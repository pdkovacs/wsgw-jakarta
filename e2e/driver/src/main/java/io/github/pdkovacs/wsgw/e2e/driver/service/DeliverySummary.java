package io.github.pdkovacs.wsgw.e2e.driver.service;

import java.time.Duration;
import java.time.Instant;

/**
 * @param stalled how long no message arrived between the first and the last one: all gaps of 10 ms or more
 */
public record DeliverySummary(Instant first, Instant last, Duration stalled) {
}
