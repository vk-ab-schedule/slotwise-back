package ru.vk.itmo.scheduler.slotwise.datagen.benchmark;

import lombok.NonNull;
import ru.vk.itmo.scheduler.slotwise.domain.Dependency;
import ru.vk.itmo.scheduler.slotwise.domain.Event;
import ru.vk.itmo.scheduler.slotwise.domain.Person;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;
import ru.vk.itmo.scheduler.slotwise.domain.Room;
import ru.vk.itmo.scheduler.slotwise.domain.SlotRange;
import ru.vk.itmo.scheduler.slotwise.domain.TimeGrid;
import ru.vk.itmo.scheduler.slotwise.domain.Weights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;

/**
 * Converts an ITC 2007 Track 1 (Examination Timetabling, {@code .exam}) instance into a SlotWise {@link Problem}.
 *
 * <p>Students with identical multi-exam enrollments are deduplicated into one conflict participant so H2
 * remains exact without redundant variables. Real student counts are enforced against room capacities (H5)
 * via capacity-tier equipment tags. {@code AFTER} constraints map to H7 dependencies, {@code EXCLUSION}
 * pairs map to shared conflict participants (H2), period durations that are too short for an exam are
 * blocked via H4, and non-zero period penalties map to S3 undesirable time.
 */
public final class ItcExamBenchmarkParser {
    private static final DateTimeFormatter PERIOD_DATE = DateTimeFormatter.ofPattern("dd:MM:yyyy");
    private static final int SLOT_MINUTES = 60;
    private static final int SLOTS_PER_DAY = 24;

    private ItcExamBenchmarkParser() {
    }

    public static Problem parse(@NonNull Path path) throws IOException {
        return parse(Files.readString(path, StandardCharsets.UTF_8));
    }

    public static Problem parse(@NonNull String content) {
        List<ExamSpec> exams = new ArrayList<>();
        List<PeriodSpec> periods = new ArrayList<>();
        List<RoomSpec> rooms = new ArrayList<>();
        List<PairConstraint> afterConstraints = new ArrayList<>();
        List<PairConstraint> exclusionConstraints = new ArrayList<>();

        String section = "";
        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                String header = line.substring(1, line.length() - 1);
                int colon = header.indexOf(':');
                section = colon >= 0 ? header.substring(0, colon) : header;
                continue;
            }
            switch (section) {
                case "Exams" -> {
                    String[] parts = line.split(",");
                    int duration = Integer.parseInt(parts[0].trim());
                    List<Integer> students = new ArrayList<>(Math.max(0, parts.length - 1));
                    for (int i = 1; i < parts.length; i++) {
                        String token = parts[i].trim();
                        if (!token.isEmpty()) {
                            students.add(Integer.parseInt(token));
                        }
                    }
                    exams.add(new ExamSpec(duration, students));
                }
                case "Periods" -> {
                    String[] parts = line.split(",");
                    if (parts.length < 4) {
                        throw new IllegalArgumentException("Invalid ITC Exam period line: " + line);
                    }
                    LocalDate date = LocalDate.parse(parts[0].trim(), PERIOD_DATE);
                    int duration = Integer.parseInt(parts[2].trim());
                    int penalty = Integer.parseInt(parts[3].trim());
                    periods.add(new PeriodSpec(date, duration, penalty));
                }
                case "Rooms" -> {
                    String[] parts = line.split(",");
                    if (parts.length < 2) {
                        throw new IllegalArgumentException("Invalid ITC Exam room line: " + line);
                    }
                    rooms.add(new RoomSpec(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())));
                }
                case "PeriodHardConstraints" -> {
                    String[] parts = line.split(",");
                    if (parts.length < 3) {
                        continue;
                    }
                    int first = Integer.parseInt(parts[0].trim());
                    String kind = parts[1].trim();
                    int second = Integer.parseInt(parts[2].trim());
                    if ("AFTER".equals(kind)) {
                        // In ITC 2007 Track 1, "e1, AFTER, e2" means e1 must take place strictly after e2.
                        afterConstraints.add(new PairConstraint(second, first));
                    } else if ("EXCLUSION".equals(kind)) {
                        exclusionConstraints.add(new PairConstraint(first, second));
                    }
                }
                case "RoomHardConstraints", "InstitutionalWeightings" -> {
                    // ROOM_EXCLUSIVE is already satisfied by H3 (one event per room);
                    // institutional soft weights are replaced by SlotWise's own objective.
                }
                default -> throw new IllegalArgumentException("Unknown ITC Exam section: " + section);
            }
        }

        if (exams.isEmpty() || periods.isEmpty() || rooms.isEmpty()) {
            throw new IllegalArgumentException("ITC Exam instance must define exams, periods and rooms");
        }
        return buildProblem(exams, periods, rooms, afterConstraints, exclusionConstraints);
    }

    private static Problem buildProblem(
            List<ExamSpec> exams,
            List<PeriodSpec> periods,
            List<RoomSpec> rooms,
            List<PairConstraint> afterConstraints,
            List<PairConstraint> exclusionConstraints) {
        LocalDate firstDate = periods.stream().map(PeriodSpec::date).min(LocalDate::compareTo).orElseThrow();
        Map<Integer, Integer> countOnDay = new TreeMap<>();
        int[] periodSlots = new int[periods.size()];
        List<SlotRange> workingPeriods = new ArrayList<>(periods.size());
        int maxSlot = 0;

        for (int i = 0; i < periods.size(); i++) {
            int dayOffset = Math.toIntExact(ChronoUnit.DAYS.between(firstDate, periods.get(i).date()));
            int slotInDay = countOnDay.merge(dayOffset, 1, Integer::sum) - 1;
            if (slotInDay >= SLOTS_PER_DAY) {
                throw new IllegalArgumentException("More than 24 periods on day offset " + dayOffset);
            }
            int slot = dayOffset * SLOTS_PER_DAY + slotInDay;
            periodSlots[i] = slot;
            maxSlot = Math.max(maxSlot, slot);
            workingPeriods.add(SlotRange.ofLength(slot, 1));
        }

        int slotCount = maxSlot + 1;
        Instant origin = firstDate.atStartOfDay(ZoneOffset.UTC).toInstant();
        TimeGrid grid = new TimeGrid(origin, ZoneOffset.UTC, SLOT_MINUTES, slotCount, workingPeriods);

        Map<Integer, List<Integer>> examsByStudent = new LinkedHashMap<>();
        for (int examIdx = 0; examIdx < exams.size(); examIdx++) {
            for (int student : exams.get(examIdx).students()) {
                examsByStudent.computeIfAbsent(student, ignored -> new ArrayList<>()).add(examIdx);
            }
        }

        // Deduplicate multi-exam students by their exact exam set so H2 conflicts stay exact.
        Set<List<Integer>> uniqueConflictProfiles = new LinkedHashSet<>();
        for (List<Integer> enrolled : examsByStudent.values()) {
            if (enrolled.size() >= 2) {
                uniqueConflictProfiles.add(List.copyOf(enrolled));
            }
        }

        List<List<Long>> participantsByExam = new ArrayList<>(exams.size());
        for (int i = 0; i < exams.size(); i++) {
            participantsByExam.add(new ArrayList<>());
        }

        long nextPersonId = 1;
        List<Person> people = new ArrayList<>();
        for (List<Integer> profile : uniqueConflictProfiles) {
            long studentId = nextPersonId++;
            people.add(new Person(studentId, Person.Role.STUDENT, List.of()));
            for (int examIdx : profile) {
                participantsByExam.get(examIdx).add(studentId);
            }
        }

        for (PairConstraint exclusion : exclusionConstraints) {
            if (exclusion.first() == exclusion.second()) {
                continue;
            }
            long blockerId = nextPersonId++;
            people.add(new Person(blockerId, Person.Role.STUDENT, List.of()));
            participantsByExam.get(exclusion.first()).add(blockerId);
            participantsByExam.get(exclusion.second()).add(blockerId);
        }

        List<Person.Busy> periodPenaltyBusy = new ArrayList<>();
        for (int i = 0; i < periods.size(); i++) {
            if (periods.get(i).penalty() > 0) {
                periodPenaltyBusy.add(new Person.Busy(SlotRange.ofLength(periodSlots[i], 1), Person.Busy.Kind.MEDIUM));
            }
        }

        List<Integer> capacityTiers = rooms.stream()
                .map(RoomSpec::capacity)
                .distinct()
                .sorted()
                .toList();
        long impossibleTier = capacityTiers.size() + 1L;

        int maxParticipants = 1;
        List<Event> events = new ArrayList<>(exams.size());
        for (int examIdx = 0; examIdx < exams.size(); examIdx++) {
            ExamSpec exam = exams.get(examIdx);
            List<Long> participants = participantsByExam.get(examIdx);

            BitSet tooShortSlots = new BitSet(slotCount);
            for (int p = 0; p < periods.size(); p++) {
                if (periods.get(p).duration() < exam.duration()) {
                    tooShortSlots.set(periodSlots[p]);
                }
            }
            boolean needsDedicatedPerson = participants.isEmpty() || !tooShortSlots.isEmpty() || !periodPenaltyBusy.isEmpty();
            if (needsDedicatedPerson) {
                List<Person.Busy> busy = new ArrayList<>(periodPenaltyBusy);
                for (int start = tooShortSlots.nextSetBit(0); start >= 0; ) {
                    int end = tooShortSlots.nextClearBit(start);
                    busy.add(new Person.Busy(new SlotRange(start, end), Person.Busy.Kind.TIMETABLE));
                    start = tooShortSlots.nextSetBit(end);
                }
                long dedicatedId = nextPersonId++;
                people.add(new Person(dedicatedId, Person.Role.STUDENT, busy));
                participants.add(dedicatedId);
            }

            maxParticipants = Math.max(maxParticipants, participants.size());
            long requiredTier = requiredCapacityTier(exam.students().size(), capacityTiers, impossibleTier);
            events.add(new Event(
                    examIdx + 1L,
                    1,
                    Event.Scope.GROUP,
                    Event.Format.ONSITE,
                    participants,
                    Event.CommissionRequirement.NONE,
                    List.of(),
                    List.of(requiredTier),
                    0));
        }

        List<Room> domainRooms = new ArrayList<>(rooms.size());
        for (int i = 0; i < rooms.size(); i++) {
            RoomSpec spec = rooms.get(i);
            List<Long> supportedTiers = new ArrayList<>();
            for (int tierIndex = 0; tierIndex < capacityTiers.size(); tierIndex++) {
                if (spec.capacity() >= capacityTiers.get(tierIndex)) {
                    supportedTiers.add(tierIndex + 1L);
                }
            }
            int effectiveCapacity = Math.max(spec.capacity(), maxParticipants);
            domainRooms.add(new Room(i + 1L, effectiveCapacity, supportedTiers, List.of(), false));
        }

        Set<List<Long>> seenDependencies = new LinkedHashSet<>();
        List<Dependency> dependencies = new ArrayList<>();
        for (PairConstraint after : afterConstraints) {
            if (after.first() == after.second()) {
                continue;
            }
            long beforeId = after.first() + 1L;
            long afterId = after.second() + 1L;
            if (seenDependencies.add(List.of(beforeId, afterId))) {
                dependencies.add(new Dependency(beforeId, afterId, 0, OptionalInt.empty()));
            }
        }

        return Problem.builder()
                .grid(grid)
                .people(people)
                .rooms(domainRooms)
                .events(events)
                .dependencies(dependencies)
                .roomChangeBuffer(0)
                .weights(Weights.DEFAULT)
                .build();
    }

    private static long requiredCapacityTier(int students, List<Integer> sortedTiers, long impossibleTier) {
        for (int i = 0; i < sortedTiers.size(); i++) {
            if (sortedTiers.get(i) >= students) {
                return i + 1L;
            }
        }
        return impossibleTier;
    }

    private record ExamSpec(int duration, List<Integer> students) {
    }

    private record PeriodSpec(LocalDate date, int duration, int penalty) {
    }

    private record RoomSpec(int capacity, int penalty) {
    }

    private record PairConstraint(int first, int second) {
    }
}
