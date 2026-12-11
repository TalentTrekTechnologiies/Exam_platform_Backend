package com.Exam.Exam_System.service;

import com.Exam.Exam_System.Entity.Section;
import com.Exam.Exam_System.repository.SectionRepository;

import java.util.List;

import org.springframework.stereotype.Service;

@Service
public class SectionService {

    private final SectionRepository sectionRepository;
    private final PaperService paperService;

    public SectionService(SectionRepository sectionRepository, PaperService paperService) {
        this.sectionRepository = sectionRepository;
        this.paperService = paperService;
    }

    public Section createSection(Section section) {
        return sectionRepository.save(section);
    }

    public List<Section> getSectionsByExam(Long examId) {
        return sectionRepository.findByExamId(examId);
    }

    // ✅ NEW UPDATE
    public Section updateSection(Long id, Section updatedSection) {
        Section existing = sectionRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Section not found"));

        existing.setName(updatedSection.getName());
        existing.setTotalMarks(updatedSection.getTotalMarks());
        existing.setQuestionsToDraw(updatedSection.getQuestionsToDraw());
        existing.setDurationMinutes(updatedSection.getDurationMinutes());

        Section saved = sectionRepository.save(existing);
        paperService.settingsChanged(saved.getExamId());
        return saved;
    }

    // ✅ NEW DELETE
    public void deleteSection(Long id) {
        sectionRepository.deleteById(id);
    }
}