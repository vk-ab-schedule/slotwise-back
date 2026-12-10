package ru.vk.itmo.scheduler.slotwise.solver.timefold;

import ai.timefold.solver.core.api.score.stream.Constraint;
import ai.timefold.solver.core.api.score.stream.ConstraintCollectors;
import ai.timefold.solver.core.api.score.stream.ConstraintFactory;
import ai.timefold.solver.core.api.score.stream.ConstraintProvider;
import ai.timefold.solver.core.api.score.stream.Joiners;
import ai.timefold.solver.core.api.score.stream.uni.UniConstraintStream;
import ru.vk.itmo.scheduler.slotwise.domain.BusyRules;
import ru.vk.itmo.scheduler.slotwise.domain.Dependency;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.CommissionSeat;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.Meeting;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.Placement;
import ru.vk.itmo.scheduler.slotwise.solver.timefold.TimefoldSchedule.UnplaceableMeeting;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static ai.timefold.solver.core.api.score.buildin.hardmediumsoftlong.HardMediumSoftLongScore.ONE_HARD;
import static ai.timefold.solver.core.api.score.buildin.hardmediumsoftlong.HardMediumSoftLongScore.ONE_MEDIUM;
import static ai.timefold.solver.core.api.score.buildin.hardmediumsoftlong.HardMediumSoftLongScore.ONE_SOFT;

public final class ScheduleConstraints implements ConstraintProvider {
    @Override
    public Constraint[] defineConstraints(ConstraintFactory factory) {
        var placed = placements(factory);
        var physical = placed.filter(placement -> !placement.room().online());
        var attendees = placed.flattenLast(ScheduleConstraints::attendees);
        var agendas = attendees.groupBy(Attendance::person, ConstraintCollectors.toList(Attendance::placement))
                .map(Agenda::measure);
        var unassigned = factory.forEachIncludingUnassigned(Meeting.class).filter(meeting -> !meeting.assigned());
        var unplaceable = factory.forEach(UnplaceableMeeting.class);

        return new Constraint[]{
                unassigned.penalize(ONE_MEDIUM).asConstraint("Unassigned events"),
                unplaceable.penalize(ONE_MEDIUM).asConstraint("Unplaceable events"),
                physical.filter(p -> p.room().busy().stream().anyMatch(p.range()::overlaps))
                        .penalize(ONE_HARD).asConstraint("H3 Room timetable"),
                physical.join(physical, Joiners.equal(p -> p.room().id()),
                                Joiners.lessThan(Placement::eventId),
                                Joiners.overlapping(p -> p.range().start(), p -> p.range().end()))
                        .penalize(ONE_HARD).asConstraint("H3 Room overlap"),
                attendees.filter(Attendance::hardBusy).penalize(ONE_HARD).asConstraint("H4 Attendee availability"),
                placed.penalizeLong(ONE_HARD, Placement::duplicateMembers).asConstraint("H6 Distinct panel members"),
                dependencies(factory, placed),
                agendas.penalizeLong(ONE_HARD, Agenda::hard).asConstraint("H2 and H10 Attendee conflicts"),
                agendas.penalizeLong(ONE_SOFT, Agenda::soft).asConstraint("S1 and S4 Teacher agendas"),
                commissionSpread(attendees),
                attendees.penalizeLong(ONE_SOFT, Attendance::undesirableCost).asConstraint("S3 Undesirable time"),
                placed.filter(p -> p.baseline() != null && !p.baseline().equals(p.assignment()))
                        .penalizeLong(ONE_SOFT, p -> p.problem().weights().movedEvents())
                        .asConstraint("S5 Changed assignment"),
                unassigned.penalizeLong(ONE_SOFT, Meeting::removalCost).asConstraint("S5 Removed assignment"),
                unplaceable.penalizeLong(ONE_SOFT, UnplaceableMeeting::removalCost)
                        .asConstraint("S5 Unplaceable baseline assignment")
        };
    }

    private static UniConstraintStream<Placement> placements(ConstraintFactory factory) {
        var meetings = factory.forEach(Meeting.class);
        var withoutCommission = meetings.filter(meeting -> meeting.event.commission().size() == 0)
                .map(meeting -> meeting.placement(List.of()));
        var withCommission = factory.forEach(CommissionSeat.class)
                .groupBy(CommissionSeat::eventId, ConstraintCollectors.toList(CommissionSeat::selected))
                .join(meetings, Joiners.equal((id, selections) -> id, meeting -> meeting.eventId))
                .map((id, selections, meeting) -> meeting.placement(selections));
        return withoutCommission.concat(withCommission);
    }

    private static Constraint dependencies(ConstraintFactory factory, UniConstraintStream<Placement> placed) {
        return factory.forEach(Dependency.class)
                .join(placed, Joiners.equal(Dependency::before, Placement::eventId))
                .join(placed, Joiners.equal((dependency, before) -> dependency.after(), Placement::eventId))
                .filter(ScheduleConstraints::violatesDependency).penalize(ONE_HARD).asConstraint("H7 Dependency");
    }

    private static boolean violatesDependency(Dependency dependency, Placement before, Placement after) {
        int days = after.day() - before.day();
        return before.range().end() > after.range().start() || days < dependency.minGapDays()
                || dependency.maxGapDays().isPresent() && days > dependency.maxGapDays().getAsInt();
    }

    private static List<Attendance> attendees(Placement placement) {
        return Stream.concat(
                        placement.event().participants().stream().map(id -> new Attendance(placement, id, false)),
                        placement.panel().stream().map(id -> new Attendance(placement, id, true)))
                .toList();
    }

    private static Constraint commissionSpread(UniConstraintStream<Attendance> attendees) {
        return attendees.filter(Attendance::onCommission)
                .groupBy(a -> a.placement().problem(), Attendance::personId,
                        ConstraintCollectors.sumLong(a -> a.placement().range().length()))
                .groupBy((problem, personId, slots) -> problem,
                        ConstraintCollectors.toList((problem, personId, slots) -> slots))
                .penalizeLong(ONE_SOFT, ScheduleConstraints::spreadCost)
                .asConstraint("S2 Commission load spread");
    }

    private static long spreadCost(Problem problem, List<Long> loads) {
        long min = loads.size() < problem.commissionPool().size() ? 0
                : loads.stream().mapToLong(Long::longValue).min().orElseThrow();
        long max = loads.stream().mapToLong(Long::longValue).max().orElseThrow();
        return (max - min) * problem.grid().slotMinutes() * problem.weights().commissionLoadSpread();
    }

    private record Attendance(Placement placement, long personId, boolean onCommission) {
        Person person() {
            return placement.problem().person(personId);
        }

        boolean hardBusy() {
            var person = person();
            return person.busy().stream().anyMatch(busy -> busy.range().overlaps(placement.range())
                    && BusyRules.isHard(person.role(), busy.kind(), placement.event().scope()));
        }

        long undesirableCost() {
            var person = person();
            long weight = placement.problem().weights().undesirableTime();
            if (weight == 0 || person.busy().isEmpty()) {
                return 0;
            }
            var range = placement.range();
            int[] coefficients = new int[range.length()];
            for (var busy : person.busy()) {
                int coefficient = BusyRules.softCoefficient(person.role(), busy.kind(), placement.event().scope());
                for (int slot = Math.max(range.start(), busy.range().start());
                     slot < Math.min(range.end(), busy.range().end()); slot++) {
                    int index = slot - range.start();
                    coefficients[index] = Math.max(coefficients[index], coefficient);
                }
            }
            long weightedSlots = 0;
            for (int coefficient : coefficients) {
                weightedSlots += coefficient;
            }
            return weight * weightedSlots * placement.problem().grid().slotMinutes();
        }
    }

    private record Agenda(long hard, long soft) {
        private static final Comparator<Placement> ORDER =
                Comparator.comparing(Placement::range).thenComparingLong(Placement::eventId);

        static Agenda measure(Person person, List<Placement> placements) {
            var problem = placements.getFirst().problem();
            boolean teacher = person.role() == Person.Role.TEACHER;
            long hard = 0;
            long gapSlots = 0;
            long switches = 0;
            int latestEnd = 0;
            int day = -1;
            Placement previousOnsite = null;
            Placement previousPreparation = null;
            for (Placement current : placements.stream().sorted(ORDER).toList()) {
                int start = current.range().start();
                if (start < latestEnd) {
                    hard++;
                } else if (teacher && day == current.day()) {
                    gapSlots += start - latestEnd;
                }
                latestEnd = Math.max(latestEnd, current.range().end());
                day = current.day();

                if (!current.room().online()) {
                    if (previousOnsite != null && previousOnsite.room().id() != current.room().id()) {
                        int gap = start - previousOnsite.range().end();
                        if (gap >= 0 && gap < problem.roomChangeBuffer()) {
                            hard++;
                        }
                        if (teacher && previousOnsite.day() == day) {
                            switches++;
                        }
                    }
                    previousOnsite = current;
                }

                if (!teacher && current.event().preparationDays() > 0) {
                    if (previousPreparation != null && day - previousPreparation.day()
                            < Math.max(current.event().preparationDays(), previousPreparation.event().preparationDays())) {
                        hard++;
                    }
                    previousPreparation = current;
                }
            }
            long soft = gapSlots * problem.grid().slotMinutes() * problem.weights().teacherGaps()
                    + switches * problem.weights().teacherRoomChanges();
            return new Agenda(hard, soft);
        }
    }
}
