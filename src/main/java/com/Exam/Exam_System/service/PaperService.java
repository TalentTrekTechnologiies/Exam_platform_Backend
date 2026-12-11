package com.Exam.Exam_System.service;

import com.Exam.Exam_System.Entity.AttemptQuestion;
import com.Exam.Exam_System.Entity.Question;
import com.Exam.Exam_System.Entity.Section;
import com.Exam.Exam_System.dto.PaperQuestionResponse;
import com.Exam.Exam_System.repository.AttemptQuestionRepository;
import com.Exam.Exam_System.repository.QuestionRepository;
import com.Exam.Exam_System.repository.SectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Owns the paper a candidate sees: which questions, in what order, with options
 * in what order. The layout is frozen at attempt start and replayed from the DB
 * thereafter.
 */
@Service
public class PaperService {

    private static final Logger log = LoggerFactory.getLogger(PaperService.class);

    /** Canonical option letters, in their authored order. */
    private static final List<String> LETTERS = List.of("A", "B", "C", "D");

    private final QuestionRepository questionRepository;
    private final SectionRepository sectionRepository;
    private final AttemptQuestionRepository attemptQuestionRepository;
    private final JdbcTemplate jdbcTemplate;

    public PaperService(QuestionRepository questionRepository,
                        SectionRepository sectionRepository,
                        AttemptQuestionRepository attemptQuestionRepository,
                        JdbcTemplate jdbcTemplate) {
        this.questionRepository = questionRepository;
        this.sectionRepository = sectionRepository;
        this.attemptQuestionRepository = attemptQuestionRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** An option in its canonical form, before any shuffling. */
    private record CanonicalOption(String letter, String text, String image) {}

    private List<CanonicalOption> canonicalOptions(Question q) {
        List<CanonicalOption> raw = List.of(
                new CanonicalOption("A", q.getOptionA(), q.getOptionAImage()),
                new CanonicalOption("B", q.getOptionB(), q.getOptionBImage()),
                new CanonicalOption("C", q.getOptionC(), q.getOptionCImage()),
                new CanonicalOption("D", q.getOptionD(), q.getOptionDImage())
        );
        // An option counts as present if it has text or an image — image-only
        // options are normal in maths and diagram questions.
        List<CanonicalOption> present = new ArrayList<>();
        for (CanonicalOption o : raw) {
            boolean hasText = o.text() != null && !o.text().isBlank();
            boolean hasImage = o.image() != null && !o.image().isBlank();
            if (hasText || hasImage) present.add(o);
        }
        return present;
    }

    /**
     * Whether a question cannot be put in front of a candidate at all.
     *
     * Type-aware, and it has to be: a coding question has no A/B/C/D, so the
     * options test alone reported every one of them as unanswerable and quietly
     * dropped the entire coding round from every paper. A coding question is
     * answerable by having a statement; whether it can be MARKED -- whether it
     * has test cases -- is a publication check, in the same place the missing
     * answer key for a multiple-choice question is caught.
     */
    private boolean unanswerable(Question q) {
        return !q.isCoding() && canonicalOptions(q).isEmpty();
    }

    /** How many questions each section sets per paper, for the sections that set fewer than all. */
    private Map<Long, Integer> drawCounts(Long examId) {
        Map<Long, Integer> draws = new HashMap<>();
        for (Section s : sectionRepository.findByExamId(examId)) {
            if (s.getQuestionsToDraw() != null && s.getQuestionsToDraw() > 0) {
                draws.put(s.getId(), s.getQuestionsToDraw());
            }
        }
        return draws;
    }

    /** How many of a section's questions one candidate sits: never more than it holds. */
    static int drawnFrom(int bank, Integer draw) {
        return draw == null || draw <= 0 ? bank : Math.min(draw, bank);
    }

    /**
     * The shape a paper for this exam should have now: section id (0 for
     * questions outside any section) to the number of questions drawn from it.
     *
     * Not necessarily the shape of a paper frozen last week. Unanswerable
     * questions are excluded for the same reason the freeze excludes them.
     */
    @Transactional(readOnly = true)
    public Map<Long, Integer> expectedShape(Long examId) {
        Map<Long, Integer> bank = new TreeMap<>();
        for (Question q : questionRepository.findByExamId(examId)) {
            if (!unanswerable(q)) bank.merge(q.getSectionId() == null ? 0L : q.getSectionId(), 1, Integer::sum);
        }
        Map<Long, Integer> draws = drawCounts(examId);
        bank.replaceAll((sectionId, held) -> drawnFrom(held, draws.get(sectionId)));
        return bank;
    }

    /**
     * The expected shape, remembered briefly.
     *
     * Asked once per candidate as a hall presses Start together, and working it
     * out reads the whole question bank. Half a minute covers that burst.
     */
    private record Remembered(Map<Long, Integer> shape, long until) {}
    private final Map<Long, Remembered> shapes = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long SHAPE_TTL_MS = 30_000;

    private Map<Long, Integer> recentShape(Long examId) {
        long now = System.currentTimeMillis();
        Remembered r = shapes.get(examId);
        if (r == null || r.until() < now) {
            r = new Remembered(expectedShape(examId), now + SHAPE_TTL_MS);
            shapes.put(examId, r);
        }
        return r.shape();
    }

    /** The paper's settings changed: the next check must look at them afresh. */
    public void settingsChanged(Long examId) {
        if (examId != null) shapes.remove(examId);
    }

    /** A frozen paper's shape. A question deleted since shows up as section -1. */
    private Map<Long, Integer> frozenShape(Long attemptId) {
        Map<Long, Integer> shape = new TreeMap<>();
        jdbcTemplate.query("""
                SELECT CASE WHEN q.id IS NULL THEN -1 ELSE COALESCE(q.section_id, 0) END AS section, COUNT(*) AS held
                  FROM attempt_questions aq
                  LEFT JOIN questions q ON q.id = aq.question_id
                 WHERE aq.attempt_id = ?
                 GROUP BY section
                """, rs -> { shape.put(rs.getLong("section"), rs.getInt("held")); }, attemptId);
        return shape;
    }

    /**
     * Makes an unstarted paper match the exam as it is configured now.
     *
     * Papers are prepared automatically as soon as an exam is published, so a
     * section set to draw forty afterwards found every paper already holding
     * all four hundred and eighty, and candidates sat those. This is checked
     * on the schedule and again as a candidate presses Start, so the setting
     * takes effect whenever it was made.
     *
     * Only for a PENDING attempt. A paper somebody is sitting, or has sat, is
     * never rebuilt: their answers are keyed to the questions they were given.
     * The attempt's row is locked before anything is read, because Start
     * updates that same row: whichever arrives second waits, and then sees
     * what the first one did.
     *
     * @return true if the paper was discarded and built again.
     */
    @Transactional
    public boolean ensurePaperMatchesSettings(Long attemptId, Long examId) {
        List<String> status = jdbcTemplate.queryForList(
                "SELECT status FROM attempts WHERE id = ? FOR UPDATE", String.class, attemptId);
        if (status.isEmpty() || !"PENDING".equals(status.get(0))) return false;

        Map<Long, Integer> have = frozenShape(attemptId);
        if (have.isEmpty()) {
            buildPaper(attemptId, examId);
            return false;
        }

        Map<Long, Integer> want = recentShape(examId);
        if (want.isEmpty() || have.equals(want)) return false;

        jdbcTemplate.update("DELETE FROM attempt_questions WHERE attempt_id = ?", attemptId);
        buildPaper(attemptId, examId);
        log.info("Rebuilt paper for attempt {}: was {}, settings now ask for {}.", attemptId, have, want);
        return true;
    }

    /**
     * Freezes the paper layout for a new attempt. Idempotent: if a layout already
     * exists for this attempt it is left untouched, so a double-tap on "Start"
     * can never hand the candidate a different paper.
     */
    @Transactional
    public void buildPaper(Long attemptId, Long examId) {
        if (attemptQuestionRepository.existsByAttemptId(attemptId)) {
            return;
        }

        List<Question> questions = new ArrayList<>(questionRepository.findByExamId(examId));
        if (questions.isEmpty()) {
            throw new IllegalStateException("This exam has no questions yet.");
        }

        // A question that cannot be put to a candidate is left out — leaving it
        // in the paper would count against their max score for nothing.
        questions.removeIf(q -> {
            boolean out = unanswerable(q);
            if (out) log.warn("Question {} has no options; excluded from exam {} paper.", q.getId(), examId);
            return out;
        });

        if (questions.isEmpty()) {
            throw new IllegalStateException("This exam has no answerable questions.");
        }

        // Keep sections contiguous: shuffle questions within a section, and shuffle
        // the section blocks, but never interleave them. A candidate jumping between
        // Physics and Chemistry mid-paper is not how these exams work.
        Map<Long, List<Question>> bySection = new LinkedHashMap<>();
        for (Question q : questions) {
            bySection.computeIfAbsent(q.getSectionId(), k -> new ArrayList<>()).add(q);
        }

        List<Long> sectionIds = new ArrayList<>(bySection.keySet());
        sectionIds.sort(Comparator.comparing(id -> id == null ? Long.MAX_VALUE : id));

        // How many of each section this candidate actually sits. A section left
        // unset draws its whole bank, which is what every exam did before this
        // existed and what most still want.
        Map<Long, Integer> drawCounts = drawCounts(examId);

        // Build the rows as plain tuples, then insert them in one JDBC batch.
        // AttemptQuestion uses IDENTITY id generation, which Hibernate cannot
        // batch — saveAll() would fire one INSERT per row. At slot-open, when
        // thousands of candidates freeze ~180-row papers within seconds, that
        // per-row chatter is the burst that hurts. A single batched statement
        // collapses each paper to essentially one round trip.
        List<Object[]> rows = new ArrayList<>();
        int order = 1;
        for (Long sectionId : sectionIds) {
            List<Question> block = bySection.get(sectionId);
            Collections.shuffle(block);

            // The draw. Already shuffled, so the first n are a fair random
            // sample — and because this runs per attempt, two candidates side
            // by side are sitting different questions, not the same set in a
            // different order. Asking for more than the bank holds takes the
            // bank: a section that loses a question the night before must not
            // stop every paper from freezing.
            block = block.subList(0, drawnFrom(block.size(), drawCounts.get(sectionId)));

            for (Question q : block) {
                List<String> letters = new ArrayList<>();
                for (CanonicalOption o : canonicalOptions(q)) letters.add(o.letter());
                Collections.shuffle(letters);
                rows.add(new Object[]{ attemptId, q.getId(), order++, String.join(",", letters) });
            }
        }

        jdbcTemplate.batchUpdate(
                "INSERT INTO attempt_questions (attempt_id, question_id, display_order, option_order) "
                        + "VALUES (?, ?, ?, ?)",
                rows);

        log.info("Froze paper for attempt {} — {} questions across {} section(s).",
                attemptId, rows.size(), sectionIds.size());
    }

    /** Replays the frozen layout. Never includes the correct answer. */
    @Transactional(readOnly = true)
    public List<PaperQuestionResponse> getPaper(Long attemptId) {
        List<AttemptQuestion> layout = attemptQuestionRepository.findByAttemptIdOrderByDisplayOrderAsc(attemptId);
        if (layout.isEmpty()) {
            throw new IllegalStateException("No paper found for this attempt.");
        }

        Map<Long, Question> questions = new HashMap<>();
        for (Question q : questionRepository.findAllById(
                layout.stream().map(AttemptQuestion::getQuestionId).toList())) {
            questions.put(q.getId(), q);
        }

        Map<Long, String> sectionNames = sectionNamesFor(questions.values());

        List<PaperQuestionResponse> paper = new ArrayList<>();
        for (AttemptQuestion aq : layout) {
            Question q = questions.get(aq.getQuestionId());
            if (q == null) continue; // question deleted after the attempt started

            // A coding question carries its statement, its limits and its worked
            // example — and no options, because there is nothing to choose
            // between. Its test cases are fetched only when code is actually
            // run, and the hidden ones never leave the server at all.
            paper.add(new PaperQuestionResponse(
                    q.getId(),
                    aq.getDisplayOrder(),
                    q.getSectionId(),
                    sectionNames.get(q.getSectionId()),
                    q.getQuestionText(),
                    q.getQuestionImage(),
                    q.getMarks() == null ? 1 : q.getMarks(),
                    q.getNegativeMarks() == null ? 0.0 : q.getNegativeMarks(),
                    q.isCoding() ? List.of() : optionsInDisplayOrder(q, aq.getOptionOrder()),
                    q.getType(),
                    q.isCoding() ? q.getConstraintsText() : null,
                    q.isCoding() ? q.getSampleInput() : null,
                    q.isCoding() ? q.getSampleOutput() : null,
                    q.isCoding() ? q.getSampleExplanation() : null,
                    q.isCoding() ? q.getStarterCode() : null,
                    q.isCoding() ? languagesFor(q) : null
            ));
        }
        return paper;
    }

    /**
     * The languages this question may be answered in.
     *
     * Sent with the paper so the editor's dropdown is right the moment the
     * question opens — a candidate should not have to wait on a second request
     * to discover they may not use Python here.
     */
    private List<Map<String, String>> languagesFor(Question q) {
        List<Map<String, String>> out = new ArrayList<>();
        String allowed = q.getAllowedLanguages();
        for (com.Exam.Exam_System.service.judge.Language language
                : com.Exam.Exam_System.service.judge.Language.all()) {
            if (allowed != null && !allowed.isBlank()) {
                boolean permitted = java.util.Arrays.stream(allowed.split(","))
                        .map(String::trim)
                        .anyMatch(a -> a.equalsIgnoreCase(language.id()));
                if (!permitted) continue;
            }
            Map<String, String> entry = new java.util.LinkedHashMap<>();
            entry.put("id", language.id());
            entry.put("label", language.label());
            out.add(entry);
        }
        return out;
    }

    /** Applies a stored permutation to a question's options. */
    public List<PaperQuestionResponse.OptionView> optionsInDisplayOrder(Question q, String optionOrder) {
        Map<String, CanonicalOption> byLetter = new HashMap<>();
        for (CanonicalOption o : canonicalOptions(q)) byLetter.put(o.letter(), o);

        List<PaperQuestionResponse.OptionView> views = new ArrayList<>();
        for (String letter : optionOrder.split(",")) {
            CanonicalOption o = byLetter.remove(letter.trim());
            if (o != null) views.add(new PaperQuestionResponse.OptionView(o.letter(), o.text(), o.image()));
        }
        // Any option added to the question after this attempt started still gets
        // shown, appended in canonical order, rather than silently vanishing.
        for (String letter : LETTERS) {
            CanonicalOption o = byLetter.get(letter);
            if (o != null) views.add(new PaperQuestionResponse.OptionView(o.letter(), o.text(), o.image()));
        }
        return views;
    }

    /**
     * Describes the paper without revealing it: section names, question counts
     * and the marking scheme. Used by the pre-exam briefing so a candidate knows
     * what they are walking into, the way a printed question paper's front page
     * would tell them.
     *
     * The paper, not the bank: a section holding 480 questions and setting 40
     * is 40 questions here, because 40 is what the candidate will be given.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> describeStructure(Long examId) {
        // Copy before mutating — the repository's list is not ours to modify.
        List<Question> questions = new ArrayList<>(questionRepository.findByExamId(examId));
        questions.removeIf(this::unanswerable);

        Map<Long, String> sectionNames = new LinkedHashMap<>();
        for (Section s : sectionRepository.findByExamId(examId)) {
            sectionNames.put(s.getId(), s.getName());
        }

        // Preserve authoring order, with any unsectioned questions grouped last.
        Map<Long, List<Question>> grouped = new LinkedHashMap<>();
        for (Long sectionId : sectionNames.keySet()) grouped.put(sectionId, new ArrayList<>());
        for (Question q : questions) {
            grouped.computeIfAbsent(q.getSectionId(), k -> new ArrayList<>()).add(q);
        }

        Map<Long, Integer> draws = drawCounts(examId);

        List<Map<String, Object>> sections = new ArrayList<>();
        int totalQuestions = 0;
        double totalMarks = 0;
        Set<Integer> awards = new LinkedHashSet<>();
        Set<Double> penalties = new LinkedHashSet<>();

        for (Map.Entry<Long, List<Question>> entry : grouped.entrySet()) {
            List<Question> block = entry.getValue();
            if (block.isEmpty()) continue;

            double blockMarks = 0;
            for (Question q : block) {
                int marks = q.getMarks() == null ? 1 : q.getMarks();
                double penalty = q.getNegativeMarks() == null ? 0.0 : Math.abs(q.getNegativeMarks());
                blockMarks += marks;
                awards.add(marks);
                penalties.add(penalty);
            }

            // Any n questions of a section come to the same marks when they are
            // all worth the same. Where they are not, this is the average paper,
            // and publishing warns that candidates' totals will differ.
            int drawn = drawnFrom(block.size(), draws.get(entry.getKey()));
            if (drawn < block.size()) {
                blockMarks = Math.round(blockMarks / block.size() * drawn * 100) / 100.0;
            }

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", sectionNames.getOrDefault(entry.getKey(), "General"));
            row.put("questionCount", drawn);
            row.put("marks", blockMarks);
            sections.add(row);

            totalQuestions += drawn;
            totalMarks += blockMarks;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sections", sections);
        out.put("totalQuestions", totalQuestions);
        out.put("totalMarks", totalMarks);
        // Only advertise a single scheme when the paper actually uses one; a mixed
        // paper must not tell the candidate something untrue about the marking.
        out.put("marksPerQuestion", awards.size() == 1 ? awards.iterator().next() : null);
        out.put("negativePerQuestion", penalties.size() == 1 ? penalties.iterator().next() : null);
        return out;
    }

    public Map<Long, String> sectionNamesFor(Collection<Question> questions) {
        Set<Long> examIds = new HashSet<>();
        for (Question q : questions) if (q.getExamId() != null) examIds.add(q.getExamId());

        Map<Long, String> names = new HashMap<>();
        for (Long examId : examIds) {
            for (Section s : sectionRepository.findByExamId(examId)) {
                names.put(s.getId(), s.getName());
            }
        }
        return names;
    }
}
