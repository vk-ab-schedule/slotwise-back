package ru.vk.itmo.scheduler.slotwise.domain.reschedule;

import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Pure domain diff between two schedules of the same {@link Problem} (M9, MODEL.md «Перестроение»).
 * Classifies every event as moved, newly assigned, unassigned, or unchanged and collects all affected people.
 */
public final class ScheduleDiff {

    public enum ChangeKind {
        MOVED,
        ASSIGNED,
        UNASSIGNED,
        UNCHANGED
    }

    public enum ChangedField {
        TIME,
        ROOM,
        COMMISSION,
        CHAIR
    }

    public record EventChange(long eventId,
                              ChangeKind kind,
                              List<ChangedField> changedFields,
                              List<Long> affectedPersonIds,
                              Assignment before,
                              Assignment after) {
    }

    public record Result(List<EventChange> changes,
                         List<Long> affectedPersonIds,
                         int movedCount,
                         int assignedCount,
                         int unassignedCount,
                         int unchangedCount) {
        public List<EventChange> changedEvents() {
            return changes.stream().filter(c -> c.kind() != ChangeKind.UNCHANGED).toList();
        }
    }

    private ScheduleDiff() {
    }

    public static Result compare(Problem problem, List<Assignment> base, List<Assignment> target) {
        Map<Long, Assignment> beforeByEvent = base.stream()
                .collect(Collectors.toMap(Assignment::eventId, Function.identity()));
        Map<Long, Assignment> afterByEvent = target.stream()
                .collect(Collectors.toMap(Assignment::eventId, Function.identity()));

        List<EventChange> changes = new ArrayList<>(problem.events().size());
        Set<Long> allAffected = new TreeSet<>();
        int moved = 0;
        int assigned = 0;
        int unassigned = 0;
        int unchanged = 0;

        for (Event event : problem.events()) {
            Assignment before = beforeByEvent.get(event.id());
            Assignment after = afterByEvent.get(event.id());
            if (before == null && after == null) {
                unchanged++;
                changes.add(new EventChange(event.id(), ChangeKind.UNCHANGED, List.of(), List.of(), null, null));
            } else if (before == null) {
                assigned++;
                List<Long> affected = affectedPeople(event, null, after);
                allAffected.addAll(affected);
                changes.add(new EventChange(event.id(), ChangeKind.ASSIGNED, List.of(), affected, null, after));
            } else if (after == null) {
                unassigned++;
                List<Long> affected = affectedPeople(event, before, null);
                allAffected.addAll(affected);
                changes.add(new EventChange(event.id(), ChangeKind.UNASSIGNED, List.of(), affected, before, null));
            } else if (before.equals(after)) {
                unchanged++;
                changes.add(new EventChange(event.id(), ChangeKind.UNCHANGED, List.of(), List.of(), before, after));
            } else {
                moved++;
                List<ChangedField> fields = diffFields(before, after);
                List<Long> affected = affectedPeople(event, before, after);
                allAffected.addAll(affected);
                changes.add(new EventChange(event.id(), ChangeKind.MOVED, fields, affected, before, after));
            }
        }
        return new Result(List.copyOf(changes), List.copyOf(allAffected), moved, assigned, unassigned, unchanged);
    }

    private static List<ChangedField> diffFields(Assignment before, Assignment after) {
        List<ChangedField> fields = new ArrayList<>(4);
        if (before.start() != after.start()) {
            fields.add(ChangedField.TIME);
        }
        if (before.roomId() != after.roomId()) {
            fields.add(ChangedField.ROOM);
        }
        if (!before.commission().equals(after.commission())) {
            fields.add(ChangedField.COMMISSION);
        }
        if (!before.chair().equals(after.chair())) {
            fields.add(ChangedField.CHAIR);
        }
        return List.copyOf(fields);
    }

    private static List<Long> affectedPeople(Event event, Assignment before, Assignment after) {
        Set<Long> people = new TreeSet<>(event.participants());
        if (before != null) {
            people.addAll(before.commission());
        }
        if (after != null) {
            people.addAll(after.commission());
        }
        return List.copyOf(people);
    }
}
