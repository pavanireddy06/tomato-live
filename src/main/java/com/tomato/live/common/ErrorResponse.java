package com.tomato.live.common;

/** The single error envelope used by every endpoint: {"error": {"code", "message", "details", "request_id"}}. */
public record ErrorResponse(Body error) {
    public record Body(String code, String message, Object details, String requestId) {}
}
