package ru.vk.itmo.scheduler.slotwise.planning;

import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PlanningSessionRepository extends JpaRepository<PlanningSessionEntity, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PlanningSessionEntity s where s.id = :id")
    Optional<PlanningSessionEntity> findForUpdate(long id);

    @Query("""
            select s.id from PlanningSessionEntity s
            where s.collectionStatus <> ru.vk.itmo.scheduler.slotwise.planning.CollectionStatus.CLOSED
              and s.collectionEndsAt <= :now
            order by s.collectionEndsAt, s.id
            """)
    List<Long> findExpiredCollections(Instant now);
}
