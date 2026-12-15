package ru.vk.itmo.scheduler.slotwise.datagen.benchmark;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import ru.vk.itmo.scheduler.slotwise.domain.Problem;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Curated real-world academic timetabling benchmarks bundled as classpath resources (MODEL.md, T7).
 */
@Getter
@Accessors(fluent = true)
@RequiredArgsConstructor
public enum ExternalBenchmark {
    /** ITC 2007 Track 3 (CB-CTT): 160 lectures, 6 rooms, 5x6 slots, tight room capacity (4 lectures exceed large rooms). */
    CBCTT_COMP01("cbctt-comp01", Family.CB_CTT, "benchmarks/cbctt/comp01.ctt", CbCttBenchmarkParser::parse),
    /** ITC 2007 Track 3 (CB-CTT): 283 lectures, 16 rooms, 5x5 slots, 70 curricula, 513 unavailabilities. */
    CBCTT_COMP02("cbctt-comp02", Family.CB_CTT, "benchmarks/cbctt/comp02.ctt", CbCttBenchmarkParser::parse),
    /** ITC 2007 Track 3 (CB-CTT): 152 lectures, 9 rooms, 6x6 slots, 139 curricula, 771 unavailabilities. */
    CBCTT_COMP05("cbctt-comp05", Family.CB_CTT, "benchmarks/cbctt/comp05.ctt", CbCttBenchmarkParser::parse),
    /** ITC 2007 Track 1 (Exam): 214 exams, 48 rooms, 32 periods, 9 AFTER dependencies. */
    EXAM_SET10("exam-set10", Family.ITC_EXAM, "benchmarks/exam/exam_comp_set10.exam", ItcExamBenchmarkParser::parse),
    /** ITC 2007 Track 1 (Exam): 78 exams, 50 rooms, 12 periods, 1653 students, EXCLUSION constraints. */
    EXAM_SET12("exam-set12", Family.ITC_EXAM, "benchmarks/exam/exam_comp_set12.exam", ItcExamBenchmarkParser::parse),
    /** TDTT (Battistutta et al., 2019): toy instance (13 defenses, 12 faculty, 3 sessions). */
    TDTT_TOY("tdtt-toy", Family.TDTT, "benchmarks/tdtt/tdtt-toy.dzn", TdttBenchmarkParser::parse),
    /** TDTT real university instance: 34 defenses, 79 faculty, 5 sessions. */
    TDTT_REAL02("tdtt-real02", Family.TDTT, "benchmarks/tdtt/tdtt-real02.dzn", TdttBenchmarkParser::parse),
    /** TDTT real university instance: 143 defenses into 144 slots, 155 faculty, 16 sessions. */
    TDTT_REAL01("tdtt-real01", Family.TDTT, "benchmarks/tdtt/tdtt-real01.dzn", TdttBenchmarkParser::parse);

    private final String id;
    private final Family family;
    private final String resourcePath;
    private final Function<String, Problem> parser;

    public Problem load() {
        try (InputStream stream = ExternalBenchmark.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (stream == null) {
                throw new IllegalStateException("Bundled benchmark resource not found: " + resourcePath);
            }
            return parser.apply(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read bundled benchmark " + id, e);
        }
    }

    public static Optional<ExternalBenchmark> find(String id) {
        String normalized = id.trim().toLowerCase(Locale.ROOT);
        for (ExternalBenchmark benchmark : values()) {
            if (benchmark.id.equals(normalized) || benchmark.name().equalsIgnoreCase(normalized)) {
                return Optional.of(benchmark);
            }
        }
        return Optional.empty();
    }

    /** Real-world instances included in solver comparison runs (excludes {@link #TDTT_TOY}). */
    public static List<ExternalBenchmark> realInstances() {
        return List.of(CBCTT_COMP01, CBCTT_COMP05, CBCTT_COMP02, EXAM_SET12, EXAM_SET10, TDTT_REAL02, TDTT_REAL01);
    }

    public enum Family {
        CB_CTT,
        ITC_EXAM,
        TDTT
    }
}
