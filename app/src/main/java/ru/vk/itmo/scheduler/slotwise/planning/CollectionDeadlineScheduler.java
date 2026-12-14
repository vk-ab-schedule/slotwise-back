package ru.vk.itmo.scheduler.slotwise.planning;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
public class CollectionDeadlineScheduler {
    private final PlanningAvailabilityService availability;

    @Scheduled(fixedDelayString = "${slotwise.solving.collection-scan-delay:PT1M}",
            initialDelayString = "${slotwise.solving.collection-scan-delay:PT1M}")
    public void closeExpiredCollections() {
        for (long id : availability.expiredCollections()) {
            try {
                availability.closeExpired(id);
            } catch (RuntimeException exception) {
                log.error("Could not close collection for session {}", id, exception);
            }
        }
    }
}
