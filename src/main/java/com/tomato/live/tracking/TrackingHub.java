package com.tomato.live.tracking;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** In-memory fan-out of order events to SSE subscribers. Single-instance by design (see ARCHITECTURE.md). */
@Component
public class TrackingHub {
    private final ConcurrentHashMap<UUID, Set<SseEmitter>> subs = new ConcurrentHashMap<>();

    public SseEmitter subscribe(UUID orderId, Object initialSnapshot) {
        SseEmitter emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30));
        subs.compute(orderId, (k, set) -> {
            Set<SseEmitter> s = set == null ? ConcurrentHashMap.newKeySet() : set;
            s.add(emitter);
            return s;
        });
        Runnable cleanup = () -> remove(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(t -> cleanup.run());
        try {
            emitter.send(SseEmitter.event().name("snapshot").data(initialSnapshot, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            cleanup.run();
        }
        return emitter;
    }

    public boolean hasSubscribers() {
        return !subs.isEmpty();
    }

    public boolean isSubscribed(UUID orderId) {
        Set<SseEmitter> set = subs.get(orderId);
        return set != null && !set.isEmpty();
    }

    public void publish(UUID orderId, String event, Object data) {
        Set<SseEmitter> set = subs.get(orderId);
        if (set == null) return;
        for (SseEmitter emitter : set) {
            try {
                emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                remove(orderId, emitter);
            }
        }
    }

    /** Ends all streams of an order (after DELIVERED or CANCELLED). */
    public void close(UUID orderId) {
        Set<SseEmitter> set = subs.remove(orderId);
        if (set == null) return;
        for (SseEmitter emitter : set) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // stream already gone
            }
        }
    }

    @Scheduled(fixedRate = 15_000)
    void heartbeat() {
        subs.forEach((orderId, set) -> {
            for (SseEmitter emitter : set) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (Exception e) {
                    remove(orderId, emitter);
                }
            }
        });
    }

    private void remove(UUID orderId, SseEmitter emitter) {
        subs.computeIfPresent(orderId, (k, set) -> {
            set.remove(emitter);
            return set.isEmpty() ? null : set;
        });
    }
}
