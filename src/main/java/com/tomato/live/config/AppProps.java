package com.tomato.live.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "tomato")
public record AppProps(
        String jwtSecret,
        String adminBootstrapKey,
        boolean evalEnabled,
        boolean mockPaymentsEnabled,
        String webhookSecret,
        long webhookToleranceSeconds,
        long riderOfflineSeconds,
        int rateLimitRps,
        Dispatch dispatch,
        Eta eta,
        Support support) {

    public record Dispatch(double radiusKm, long offerTtlSeconds, int workers, long retrySeconds, long giveUpMinutes) {}

    public record Eta(double speedKmh, double roadFactor) {}

    public record Support(String anthropicApiKey, String model) {}
}
