package ru.vk.itmo.scheduler.slotwise.solving;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import ru.vk.itmo.scheduler.slotwise.solving.api.dto.SolverJobResponse;

import java.io.IOException;
import java.time.Duration;

@Slf4j
@Service
@RequiredArgsConstructor
public class SolverJobEvents {
    private static final Duration STREAM_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(1);

    private final SolvingService solving;
    private final SessionRepository<? extends Session> sessions;

    public SseEmitter stream(long jobId, long userId, String loginSessionId) {
        // Check ownership before sending headers so a missing or foreign job returns Problem Details.
        var initial = solving.job(jobId, userId);
        var emitter = new SseEmitter(STREAM_TIMEOUT.toMillis());
        Thread worker = Thread.ofVirtual().unstarted(() -> sendUpdates(emitter, initial, userId, loginSessionId));
        emitter.onCompletion(worker::interrupt);
        emitter.onTimeout(() -> {
            worker.interrupt();
            emitter.complete();
        });
        emitter.onError(error -> worker.interrupt());
        worker.start();
        return emitter;
    }

    private void sendUpdates(SseEmitter emitter, SolverJobResponse state, long userId, String loginSessionId) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (sessions.findById(loginSessionId) == null) {
                    emitter.complete();
                    return;
                }
                emitter.send(SseEmitter.event().name("job").data(state, MediaType.APPLICATION_JSON));
                if (state.status() != SolverJobStatus.QUEUED && state.status() != SolverJobStatus.RUNNING) {
                    emitter.complete();
                    return;
                }
                Thread.sleep(PROGRESS_INTERVAL);
                state = solving.job(state.id(), userId);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // Servlet async error handling closes the emitter after a failed write.
        } catch (RuntimeException failure) {
            log.warn("Could not continue streaming job {}", state.id(), failure);
            emitter.complete();
        }
    }
}
