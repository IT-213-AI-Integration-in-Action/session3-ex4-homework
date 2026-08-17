package com.rikkei.academy.hr.service;

import com.rikkei.academy.hr.entity.Candidate;
import com.rikkei.academy.hr.extraction.CandidateExtraction;
import com.rikkei.academy.hr.repository.CandidateRepository;
import org.springframework.ai.chat.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.regex.Pattern;

@Service
public class CandidateETLService {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Pattern PHONE_PATTERN =
            Pattern.compile("^(\\+?\\d{1,3})?[-.\\s]?\\d{9,12}$");

    private static final String EXTRACT_PROMPT = """
            [VAI TRÒ]
            Bạn là bộ trích xuất hồ sơ ứng viên của Rikkei Academy HR. Chỉ trả về JSON thuần, không thêm lời thoại.

            [MỤC TIÊU]
            Từ CV văn bản thô bên dưới, trích xuất: họ tên, số điện thoại, email, danh sách kỹ năng, số năm kinh nghiệm.

            [CV CỦA ỨNG VIÊN]
            %s

            [RÀNG BUỘC]
            1. CHỈ trả về 1 chuỗi JSON hợp lệ, không bọc ```json, không lời mở đầu/kết luận.
            2. Nếu không tìm thấy trường: fullName, phone, email dùng chuỗi rỗng ""; yearsExperience dùng 0; skills dùng [].
            3. yearsExperience là số (có thể thập phân), không kèm chữ "năm".

            [ĐỊNH DẠNG ĐẦU RA]
            %s

            --- BẮT ĐẦU PHẢN HỒI BẰNG KÝ TỰ { NGAY LẬP TỨC ---
            """;

    private final ChatModel chatModel;
    private final CandidateRepository candidateRepository;

    public CandidateETLService(ChatModel chatModel, CandidateRepository candidateRepository) {
        this.chatModel = chatModel;
        this.candidateRepository = candidateRepository;
    }

    /**
     * Điểm vào của pipeline ETL.
     * KHÔNG đánh dấu @Transactional: lời gọi LLM (network, 15-30s) nằm NGOÀI
     * phạm vi transaction để không chiếm kết nối connection pool.
     */
    public Candidate processResume(String resumeText) {
        CandidateExtraction extraction = extract(resumeText);
        validate(extraction);
        return saveCandidate(extraction);
    }

    private CandidateExtraction extract(String resumeText) {
        BeanOutputConverter<CandidateExtraction> converter =
                new BeanOutputConverter<>(CandidateExtraction.class);

        String prompt = EXTRACT_PROMPT.formatted(resumeText, converter.getFormatInstructions());
        String json = chatModel.call(new Prompt(prompt))
                .getResult()
                .getOutput()
                .getText();
        return converter.convert(json);
    }

    private void validate(CandidateExtraction ex) {
        if (ex.fullName() == null || ex.fullName().isBlank()) {
            throw new IllegalArgumentException("Lỗi nghiệp vụ: Họ tên ứng viên không được trống.");
        }
        if (ex.email() == null || !EMAIL_PATTERN.matcher(ex.email()).matches()) {
            throw new IllegalArgumentException("Lỗi nghiệp vụ: Email không hợp lệ -> " + ex.email());
        }
        if (ex.phone() != null && !ex.phone().isBlank()
                && !PHONE_PATTERN.matcher(ex.phone()).matches()) {
            throw new IllegalArgumentException("Lỗi nghiệp vụ: Số điện thoại không hợp lệ -> " + ex.phone());
        }
        if (ex.yearsExperience() < 0) {
            throw new IllegalArgumentException("Lỗi nghiệp vụ: Số năm kinh nghiệm phải >= 0.");
        }
        if (ex.skills() == null || ex.skills().isEmpty()) {
            throw new IllegalArgumentException("Lỗi nghiệp vụ: CV cần có ít nhất 1 kỹ năng.");
        }
    }

    /**
     * Transaction riêng, ngắn: chỉ gói gọn bước ghi DB.
     * Kết nối pool chỉ được giữ trong vài mili-giây.
     */
    @Transactional
    public Candidate saveCandidate(CandidateExtraction ex) {
        Candidate candidate = new Candidate(
                ex.fullName().trim(),
                ex.phone().trim(),
                ex.email().trim(),
                ex.skills().stream().map(String::trim).toList(),
                ex.yearsExperience());
        return candidateRepository.save(candidate);
    }
}