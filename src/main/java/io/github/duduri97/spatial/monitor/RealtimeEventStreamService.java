package io.github.duduri97.spatial.monitor;

import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-polling Server-Sent Events (SSE) event hub with bounded ring buffer and Last-Event-ID replay.
 * Guarantees reconnect clients recover missed security, cache-invalidation, and telemetry events without polling.
 */
@Service
public class RealtimeEventStreamService {

    public static final int RING_BUFFER_CAPACITY = 256;
    public static final int MAX_SUBSCRIBERS = 64;

    public record StreamEvent(
            long id,
            String eventType,
            String severity,
            String source,
            String message,
            String occurredAt
    ) {
    }

    public record StreamStatus(
            int activeSubscribers,
            int bufferedEvents,
            long latestEventId,
            long totalPublishedEvents,
            long totalReplayedEvents
    ) {
    }

    private final AtomicLong idSeq = new AtomicLong(0L);
    private final AtomicLong totalPublished = new AtomicLong(0L);
    private final AtomicLong totalReplayed = new AtomicLong(0L);
    private final Deque<StreamEvent> ringBuffer = new ArrayDeque<>(RING_BUFFER_CAPACITY);
    private final CopyOnWriteArrayList<SseEmitter> subscribers = new CopyOnWriteArrayList<>();

    public RealtimeEventStreamService() {
        publish("SYSTEM_READY", "INFO", "spatial-openapi-sdk",
                "SSE Last-Event-ID replay stream initialized (ringBuffer=256)");
    }

    public StreamEvent publish(String eventType, String severity, String source, String message) {
        String safeMsg = message != null && message.length() > 300 ? message.substring(0, 300) : String.valueOf(message);
        StreamEvent event;
        synchronized (ringBuffer) {
            event = new StreamEvent(
                    idSeq.incrementAndGet(),
                    eventType,
                    severity,
                    source,
                    safeMsg,
                    Instant.now().toString()
            );
            if (ringBuffer.size() >= RING_BUFFER_CAPACITY) {
                ringBuffer.pollFirst();
            }
            ringBuffer.addLast(event);
        }
        totalPublished.incrementAndGet();

        for (SseEmitter emitter : subscribers) {
            try {
                emitter.send(SseEmitter.event()
                        .id(String.valueOf(event.id()))
                        .name(event.eventType())
                        .data(event));
            } catch (IOException | IllegalStateException ex) {
                subscribers.remove(emitter);
            }
        }
        return event;
    }

    public List<StreamEvent> replaySince(long lastEventId) {
        List<StreamEvent> missed = new ArrayList<>();
        synchronized (ringBuffer) {
            for (StreamEvent ev : ringBuffer) {
                if (ev.id() > lastEventId) {
                    missed.add(ev);
                }
            }
        }
        if (!missed.isEmpty()) {
            totalReplayed.addAndGet(missed.size());
        }
        return missed;
    }

    public SseEmitter subscribe(Long lastEventId, long timeoutMs) {
        while (subscribers.size() >= MAX_SUBSCRIBERS) {
            SseEmitter oldest = subscribers.remove(0);
            oldest.complete();
        }
        SseEmitter emitter = new SseEmitter(timeoutMs);
        emitter.onCompletion(() -> subscribers.remove(emitter));
        emitter.onTimeout(() -> subscribers.remove(emitter));
        emitter.onError(ex -> subscribers.remove(emitter));

        try {
            long cursor = lastEventId == null ? Math.max(0L, idSeq.get() - 5) : Math.max(0L, lastEventId);
            List<StreamEvent> backlog = replaySince(cursor);
            for (StreamEvent ev : backlog) {
                emitter.send(SseEmitter.event()
                        .id(String.valueOf(ev.id()))
                        .name(ev.eventType())
                        .data(ev));
            }
            emitter.send(SseEmitter.event()
                    .name("HEARTBEAT")
                    .data(Map.of(
                            "latestEventId", idSeq.get(),
                            "replayedCount", backlog.size(),
                            "timestamp", Instant.now().toString()
                    )));
            subscribers.add(emitter);
        } catch (IOException | IllegalStateException ex) {
            subscribers.remove(emitter);
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    public StreamStatus getStatus() {
        int buffered;
        synchronized (ringBuffer) {
            buffered = ringBuffer.size();
        }
        return new StreamStatus(
                subscribers.size(),
                buffered,
                idSeq.get(),
                totalPublished.get(),
                totalReplayed.get()
        );
    }
}
