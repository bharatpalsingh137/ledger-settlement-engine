package com.example.ledger.reconciliation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Thresholds for anomaly detection (bound from {@code ledger.reconciliation.*}).
 *
 * @param outlierZScore      entries at least this many standard deviations above the rolling mean are flagged
 * @param minHistory         minimum number of earlier entries needed before outlier scoring starts
 * @param rollingWindow      number of earlier entries in the rolling baseline
 * @param burstWindowSeconds sliding window used for burst detection
 * @param burstCount         number of entries inside the window that constitutes a burst
 */
@ConfigurationProperties(prefix = "ledger.reconciliation")
public record ReconciliationProperties(
        @DefaultValue("3.0") double outlierZScore,
        @DefaultValue("5") int minHistory,
        @DefaultValue("20") int rollingWindow,
        @DefaultValue("60") long burstWindowSeconds,
        @DefaultValue("5") int burstCount) {
}
