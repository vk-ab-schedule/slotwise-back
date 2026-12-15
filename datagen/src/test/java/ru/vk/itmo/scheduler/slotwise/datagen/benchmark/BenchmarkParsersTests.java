package ru.vk.itmo.scheduler.slotwise.datagen.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import ru.vk.itmo.scheduler.slotwise.domain.Assignment;
import ru.vk.itmo.scheduler.slotwise.domain.CommissionCandidate;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.validation.ScheduleValidator;
import ru.vk.itmo.scheduler.slotwise.domain.validation.Violation;

import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BenchmarkParsersTests {

    @ParameterizedTest
    @EnumSource(ExternalBenchmark.class)
    void bundledBenchmarksLoadIntoValidProblems(ExternalBenchmark benchmark) {
        Problem problem = benchmark.load();

        assertThat(problem.events()).isNotEmpty();
        assertThat(problem.rooms()).isNotEmpty();
        assertThat(problem.people()).isNotEmpty();
        assertThat(problem.grid().workingPeriods()).isNotEmpty();
        assertThat(ExternalBenchmark.find(benchmark.id())).contains(benchmark);
    }

    @Test
    void cbCttParsesCoursesCurriculaCapacityTiersAndCourseSpecificUnavailability() {
        Problem comp01 = ExternalBenchmark.CBCTT_COMP01.load();
        assertThat(comp01.events()).hasSize(160);
        assertThat(comp01.rooms()).hasSize(6);
        assertThat(comp01.grid().workingPeriods()).hasSize(5);
        assertThat(comp01.people()).filteredOn(p -> p.role() == Person.Role.TEACHER).hasSize(24);
        assertThat(comp01.events()).allMatch(e -> e.duration() == 1 && e.scope() == Event.Scope.GROUP
                && e.format() == Event.Format.ONSITE && e.equipment().size() == 1);

        Problem comp05 = ExternalBenchmark.CBCTT_COMP05.load();
        assertThat(comp05.events()).hasSize(152);
        assertThat(comp05.rooms()).hasSize(9);
        assertThat(comp05.grid().workingPeriods()).hasSize(6);

        // Two courses share one teacher, but only the second is unavailable in day 0 period 0.
        String sample = """
                Name: Mini
                Courses: 2
                Rooms: 2
                Days: 2
                Periods_per_day: 2
                Curricula: 1
                Constraints: 1

                COURSES:
                c1 t1 1 1 50
                c2 t1 1 1 20

                ROOMS:
                rSmall 25
                rLarge 60

                CURRICULA:
                q1 2 c1 c2

                UNAVAILABILITY_CONSTRAINTS:
                c2 0 0

                END.
                """;
        Problem mini = CbCttBenchmarkParser.parse(sample);
        assertThat(mini.events()).hasSize(2);
        Person teacher = mini.people().stream().filter(p -> p.role() == Person.Role.TEACHER).findFirst().orElseThrow();
        assertThat(teacher.busy()).isEmpty();

        Event largeCourse = mini.event(1);
        Event smallCourse = mini.event(2);
        List<Room> fittingLarge = mini.rooms().stream()
                .filter(r -> r.equipment().containsAll(largeCourse.equipment()))
                .toList();
        List<Room> fittingSmall = mini.rooms().stream()
                .filter(r -> r.equipment().containsAll(smallCourse.equipment()))
                .toList();
        assertThat(fittingLarge).hasSize(1);
        assertThat(fittingSmall).hasSize(2);
        assertThat(smallCourse.participants()).anyMatch(id -> !mini.person(id).busy().isEmpty());
        assertThat(largeCourse.participants()).noneMatch(id -> !mini.person(id).busy().isEmpty());
    }

    @Test
    void itcExamParsesAfterDependenciesExclusionsDurationBlocksAndCapacityTiers() {
        Problem set10 = ExternalBenchmark.EXAM_SET10.load();
        assertThat(set10.events()).hasSize(214);
        assertThat(set10.rooms()).hasSize(48);
        assertThat(set10.grid().workingPeriods()).hasSize(32);
        assertThat(set10.dependencies()).hasSize(9);

        Problem set12 = ExternalBenchmark.EXAM_SET12.load();
        assertThat(set12.events()).hasSize(78);
        assertThat(set12.rooms()).hasSize(50);
        assertThat(set12.grid().workingPeriods()).hasSize(12);
        // 190-minute exams cannot be placed in period 0 (130 minutes).
        assertThat(set12.event(1).participants())
                .anyMatch(id -> set12.person(id).busy().stream().anyMatch(b -> b.range().start() == 0));

        String sample = """
                [Exams:2]
                180, 1, 2, 3
                120, 4
                [Periods:2]
                01:06:2026, 09:00:00, 120, 0
                02:06:2026, 09:00:00, 180, 5
                [Rooms:2]
                2, 0
                5, 0
                [PeriodHardConstraints]
                0, AFTER, 1
                0, EXCLUSION, 1
                [RoomHardConstraints]
                [InstitutionalWeightings]
                """;
        Problem mini = ItcExamBenchmarkParser.parse(sample);
        assertThat(mini.dependencies()).singleElement().satisfies(dep -> {
            assertThat(dep.before()).isEqualTo(2L);
            assertThat(dep.after()).isEqualTo(1L);
            assertThat(dep.minGapDays()).isZero();
        });
        assertThat(mini.event(1).participants()).anyMatch(mini.event(2).participants()::contains);
        // Period 1 has penalty 5 -> mapped to MEDIUM busy time (S3).
        assertThat(mini.people()).anyMatch(p -> p.busy().stream().anyMatch(b -> b.kind() == Person.Busy.Kind.MEDIUM));
    }

    @Test
    void tdttParsesCommissionsChairsUnavailabilityAndSimultaneousSessions() {
        Problem toy = ExternalBenchmark.TDTT_TOY.load();
        assertThat(toy.events()).hasSize(13);
        assertThat(toy.commissionPool()).hasSize(12);
        assertThat(toy.commissionPool()).filteredOn(CommissionCandidate::canChair).hasSize(3);
        // Sessions 1 and 3 are simultaneous -> 2 blocks, 3 per-session rooms (each open only in its block).
        assertThat(toy.grid().workingPeriods()).hasSize(2);
        assertThat(toy.rooms()).hasSize(3);
        assertThat(toy.rooms()).allMatch(room -> room.busy().size() == 1);
        assertThat(toy.events()).allSatisfy(event -> {
            assertThat(event.commission()).isEqualTo(new Event.CommissionRequirement(4, true));
            assertThat(event.participants()).hasSize(2).containsAll(event.commissionExcluded());
        });
        // Supervisor #1 is unavailable in session #1 (room 1) but available in parallel session #3 (room 3).
        List<Long> validCommission = List.of(2L, 3L, 6L, 7L);
        Assignment inForbiddenSession1 = new Assignment(1L, 0, 1L, validCommission, OptionalLong.of(2L));
        Assignment inAllowedSession3 = new Assignment(1L, 0, 3L, validCommission, OptionalLong.of(2L));
        assertThat(ScheduleValidator.validate(toy, List.of(inForbiddenSession1)).violations())
                .extracting(Violation::reason)
                .contains(Violation.Reason.ROOM_LACKS_EQUIPMENT);
        assertThat(ScheduleValidator.validate(toy, List.of(inAllowedSession3)).violations()).isEmpty();

        Problem real02 = ExternalBenchmark.TDTT_REAL02.load();
        assertThat(real02.events()).hasSize(34);
        assertThat(real02.commissionPool()).hasSize(79);
        assertThat(real02.commissionPool()).filteredOn(CommissionCandidate::canChair).hasSize(19);
        assertThat(real02.rooms()).hasSize(1);
        assertThat(real02.rooms().getFirst().equipment()).isEmpty();
        assertThat(real02.grid().workingPeriods()).hasSize(5);

        Problem real01 = ExternalBenchmark.TDTT_REAL01.load();
        assertThat(real01.events()).hasSize(143);
        assertThat(real01.commissionPool()).hasSize(155);
        assertThat(real01.rooms()).hasSize(1);
        assertThat(real01.grid().workingPeriods()).hasSize(16);
    }

    @Test
    void parsersRejectMalformedInput() {
        assertThatThrownBy(() -> CbCttBenchmarkParser.parse("Name: Empty\nEND."))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ItcExamBenchmarkParser.parse("[Exams:0]\n[Periods:0]\n[Rooms:0]"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TdttBenchmarkParser.parse("Sessions = 1;"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
