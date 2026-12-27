package com.tomato.live.support;

import java.util.LinkedHashMap;
import java.util.Map;

/** Result of classifying why an order is (or is not) late. reason is one of a fixed enum so ops can aggregate it. */
public record DelayAnalysis(String reason, boolean delayed, String explanation, Map<String, Object> evidence) {
    public Map<String, Object> asMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", reason);
        m.put("delayed", delayed);
        m.put("explanation", explanation);
        m.put("evidence", evidence);
        return m;
    }
}
