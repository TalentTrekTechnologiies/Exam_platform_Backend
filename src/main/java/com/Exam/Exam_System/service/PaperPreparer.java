package com.Exam.Exam_System.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds papers for candidates who have none, without anyone pressing a button.
 *
 * Papers are prepared in advance so that a hall pressing Start together is a
 * status change each, not hundreds of papers built in the same second. That
 * used to be a "Prepare papers" button staff had to remember after importing
 * questions, and again after every late enrolment; publishing now prepares
 * them, and this catches everyone added afterwards -- and every exam that was
 * published before publishing did.
 *
 * It also rebuilds papers nobody has started when the exam's questions or
 * per-section counts change after they were prepared. A paper that has been
 * started is never touched.
 */
@Component
public class PaperPreparer {

    private static final Logger log = LoggerFactory.getLogger(PaperPreparer.class);

    private final JdbcTemplate jdbc;
    private final AttemptService attemptService;
    private final PaperService paperService;

    /** The shape each exam's waiting papers were last checked against. */
    private final Map<Long, Map<Long, Integer>> checked = new HashMap<>();

    public PaperPreparer(JdbcTemplate jdbc, AttemptService attemptService, PaperService paperService) {
        this.jdbc = jdbc;
        this.attemptService = attemptService;
        this.paperService = paperService;
    }

    /**
     * Unstarted papers of published exams, brought in line with settings
     * changed since. Papers are only read when the exam's shape is not the one
     * they were last checked against, so an exam nobody is editing costs one
     * look at its questions.
     */
    @Scheduled(initialDelayString = "${exam.refresh.initial-delay-ms:45000}",
               fixedDelayString = "${exam.refresh.interval-ms:60000}")
    public void refreshChangedExams() {
        List<Long> exams;
        try {
            exams = jdbc.queryForList("""
                    SELECT e.id
                      FROM exams e
                     WHERE e.published = 1
                       AND EXISTS (SELECT 1 FROM exam_slots s
                                    WHERE s.exam_id = e.id AND s.end_time > NOW())
                       AND EXISTS (SELECT 1 FROM attempts a
                                    WHERE a.exam_id = e.id AND a.status = 'PENDING')
                    """, Long.class);
        } catch (RuntimeException e) {
            log.warn("Could not look for papers to refresh: {}", e.toString());
            return;
        }

        checked.keySet().retainAll(exams);
        for (Long examId : exams) {
            try {
                Map<Long, Integer> shape = paperService.expectedShape(examId);
                if (shape.equals(checked.get(examId))) continue;
                paperService.settingsChanged(examId);
                attemptService.refreshUnstarted(examId);
                checked.put(examId, shape);
            } catch (RuntimeException e) {
                // Left unrecorded, so the next round tries again.
                log.warn("Refreshing papers for exam {} failed: {}", examId, e.toString());
            }
        }
    }

    /** Published exams with a sitting still to finish, and someone in them without a paper. */
    @Scheduled(initialDelayString = "${exam.prepare.initial-delay-ms:60000}",
               fixedDelayString = "${exam.prepare.interval-ms:120000}")
    public void prepareWaitingCandidates() {
        List<Long> exams;
        try {
            exams = jdbc.queryForList("""
                    SELECT DISTINCT es.exam_id
                      FROM exam_student es
                      JOIN exams e ON e.id = es.exam_id
                      LEFT JOIN attempts a ON a.student_id = es.student_id AND a.exam_id = es.exam_id
                     WHERE e.published = 1
                       AND a.id IS NULL
                       AND EXISTS (SELECT 1 FROM exam_slots s
                                    WHERE s.exam_id = e.id AND s.end_time > NOW())
                    """, Long.class);
        } catch (RuntimeException e) {
            log.warn("Could not look for candidates without a paper: {}", e.toString());
            return;
        }

        for (Long examId : exams) {
            try {
                attemptService.prepareMissing(examId);
            } catch (RuntimeException e) {
                // One exam's trouble is not every exam's: carry on with the rest.
                log.warn("Preparing papers for exam {} failed: {}", examId, e.toString());
            }
        }
    }
}
