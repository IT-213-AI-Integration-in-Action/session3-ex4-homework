# Bài 4: Module ETL Resume Parser (Rikkei Academy HR)

## 1. Tổng quan kiến trúc (Solution Architecture)

Module ETL gồm 3 giai đoạn:

```
+----------------+   +---------------------+   +-------------------------+
|  EXTRACT       |   |  TRANSFORM          |   |  LOAD                   |
|  Văn bản CV    |-->|  LLM + BeanOutput   |-->|  Validation + JPA       |
|  thô (String)  |   |  -> CandidateRecord |   |  -> SQL Database        |
+----------------+   +---------------------+   +-------------------------+
```

---

## 2. Sơ đồ ASCII luồng dữ liệu (Data Flow Diagram)

```
  NGUỒN CV (email, upload, ATS)               DATABASE (MySQL/PostgreSQL)
  +---------------------+                      +--------------------------+
  |  CV text thô phi    |                      |  tables: candidates,     |
  |  cấu trúc (String)  |                      |  candidate_skills        |
  +----------+----------+                      +------------+-------------+
             |                                            ^
             | 1. processResume(resumeText)               | 8. INSERT (commit)
             v                                            |
  +---------------------+                      +----------+-----------+
  |  CandidateETLService |                      |  CandidateRepository  |
  +----------+----------+                      |  (JpaRepository)      |
             |                                  +----------+-----------+
             | 2. Build prompt + formatInstructions            ^
             v                                   +------------+------------+
  +---------------------+                       |  Spring Data JPA        |
  |  ChatModel (LLM)    |                       |  (Hibernate)            |
  |  .call(prompt)      |                       +------------+------------+
  +----------+----------+                                   ^
             | 3. JSON thô                                   |
             v                                   +------------+------------+
  +---------------------+                       |  Candidate@Table        |
  |  BeanOutputConverter|                       |  @ElementCollection     |
  |  .convert(json)     |                       +-------------------------+
  +----------+----------+
             |
             | 4. CandidateExtraction (Record)
             v
  +---------------------+
  |  validate(...)      |  <-- 02+ validation nghiệp vụ
  |  - fullName !blank  |       (fail nhanh -> throw,
  |  - email regex      |        KHÔNG gọi DB)
  |  - yearsExperience  |
  |    >= 0, skills ![] |
  +----------+----------+
             | 5. hợp lệ? ---NO--> throw IllegalArgumentException (rollback, log)
             v YES
  +---------------------+
  |  toEntity(...)      |  <-- Map Record -> @Entity Candidate
  +----------+----------+
             | 6. candidateRepository.save(candidate)
             v
  +---------------------+
  |  Transactional      |  <-- begin tx -> flush -> INSERT -> commit
  |  (chỉ gói chân save)|      (kết nối pool chỉ giữ ~ms)
  +---------------------+
```

---

## 3. Mã nguồn Java hoàn chỉnh

### 3.1 Record `CandidateExtraction`

```java
package com.rikkei.academy.hr.extraction;

import java.util.List;

/**
 * DTO do LLM trả về qua BeanOutputConverter.
 * Trường name trùng key JSON của formatInstructions.
 */
public record CandidateExtraction(
        String fullName,
        String phone,
        String email,
        List<String> skills,
        double yearsExperience
) {}
```

### 3.2 Entity `Candidate` (JPA)

```java
package com.rikkei.academy.hr.entity;

import jakarta.persistence.*;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "candidates")
public class Candidate {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    @Column(name = "phone")
    private String phone;

    @Column(name = "email", nullable = false, unique = true)
    private String email;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "candidate_skills", joinColumns = @JoinColumn(name = "candidate_id"))
    @Column(name = "skill")
    private List<String> skills = new ArrayList<>();

    @Column(name = "years_experience")
    private double yearsExperience;

    protected Candidate() { } // bắt buộc cho JPA

    public Candidate(String fullName, String phone, String email,
                     List<String> skills, double yearsExperience) {
        this.fullName = fullName;
        this.phone = phone;
        this.email = email;
        this.skills = skills;
        this.yearsExperience = yearsExperience;
    }

    public Long getId() { return id; }
    public String getFullName() { return fullName; }
    public String getPhone() { return phone; }
    public String getEmail() { return email; }
    public List<String> getSkills() { return skills; }
    public double getYearsExperience() { return yearsExperience; }
}
```

### 3.3 Repository `CandidateRepository`

```java
package com.rikkei.academy.hr.repository;

import com.rikkei.academy.hr.entity.Candidate;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface CandidateRepository extends JpaRepository<Candidate, Long> {

    Optional<Candidate> findByEmail(String email);
}
```

### 3.4 Service `CandidateETLService`

```java
package com.rikkei.academy.hr.service;

import com.rikkei.academy.hr.entity.Candidate;
import com.rikkei.academy.hr.extraction.CandidateExtraction;
import com.rikkei.academy.hr.repository.CandidateRepository;
import org.springframework.ai.chat.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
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
     * LƯU Ý: không @Transactional trên method này
     * -> gọi LLM (network, 15-30s) NẰM NGOÀI phạm vi transaction (xem trade-off mục 5).
     */
    public Candidate processResume(String resumeText) {
        // ===== 1. EXTRACT + 2. TRANSFORM (gọi mạng, không giữ kết nối DB) =====
        CandidateExtraction extraction = extract(resumeText);

        // ===== 2b. VALIDATION nghiệp vụ (fail nhanh, trước khi chạm DB) =====
        validate(extraction);

        // ===== 3. LOAD (transaction ngắn, chỉ gói INSERT) =====
        return saveCandidate(extraction);
    }

    /** Giai đoạn Extract + Transform: gọi LLM rồi chuyển JSON -> Record. */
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

    /** Giai đoạn validation: >= 2 quy tắc nghiệp vụ. Ném ngoại lệ -> KHÔNG lưu. */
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

    /** Giai đoạn Load: map Record -> Entity rồi lưu (transaction riêng, ngắn). */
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
```

### 3.5 Kiểm chứng nhanh (hàm main / test)

```java
CandidateETLService svc = new CandidateETLService(chatModel, candidateRepository);

String cv = """
    NGUYỄN VĂN A
    Email: a.nguyen@gmail.com | SDT: 0901234567
    Kinh nghiệm: 5 năm Java Developer.
    Kỹ năng: Java, Spring Boot, MySQL, Docker.
    """;

Candidate saved = svc.processResume(cv);
// saved.getFullName() -> "Nguyễn Văn A"
// saved.getSkills()   -> [Java, Spring Boot, MySQL, Docker]
// saved.getId()       -> 1 (đã INSERT thành công vào DB)
```

---

## 4. Phân tích Trade-off: `@Transactional` và lời gọi LLM (network call)

### Mô hình A — LLM call NẰM TRONG transaction (SAI)

```java
@Transactional
public Candidate processResume(String resumeText) {
    CandidateExtraction ex = extract(resumeText); // 15-30s giữ kết nối DB
    validate(ex);
    return candidateRepository.save(ex);
}
```

| | Phân tích |
|---|---|
| **Connection pooling** | `DataSourceTransactionManager` **mở kết nối ngay khi method bắt đầu** và giữ cho tới khi commit. Trong 15–30s gọi LLM, kết nối bị **chiếm giữ (held) vô ích**. Với pool mặc định HikariCP (~10 conn) và 10+ CV tới đồng thời → **cạn kiệt pool**, mọi request khác phải chờ `connectionTimeout` rồi fail. |
| **Khóa DB / Isolation** | Nếu transaction đồng thời ghi/xóa trên cùng bảng, lock bị kéo dài theo thời gian gọi mạng → tăng xung đột (deadlock/lock wait timeout). |
| **Rollback** | Lợi ích duy nhất: lỗi LLM cũng rollback mọi thao tác DB. Nhưng giai đoạn extract **không ghi gì vào DB** nên chẳng có gì để rollback — lợi ích này **ảo**. Ngược lại, nếu bản thân `convert` ném lỗi sau khi `save` đã flush một phần, toàn bộ bị rollback dù dữ liệu hợp lệ. |
| **Kết luận** | Chiếm tài nguyên DB đắt giá cho một tác vụ thuần network → **không nên dùng**. |

### Mô hình B — LLM call NẰM NGOÀI transaction (ĐÚNG, đã áp dụng trong code)

```java
public Candidate processResume(String resumeText) { // KHÔNG @Transactional
    CandidateExtraction ex = extract(resumeText);    // gọi LLM, KHÔNG giữ conn
    validate(ex);
    return saveCandidate(ex);                        // @Transactional chỉ ở đây
}

@Transactional
public Candidate saveCandidate(CandidateExtraction ex) { // ms thay vì 20s
    return candidateRepository.save(ex);
}
```

| | Phân tích |
|---|---|
| **Connection pooling** | Kết nối DB chỉ được mở **trong phạm vi `saveCandidate`** — vài mili-giây cho INSERT. Pool thoải mái phục vụ song song; lời gọi LLM 15–30s hoàn toàn không đụng tới kết nối. |
| **Rollback** | Transaction chỉ bao quanh bước ghi DB: nếu INSERT fail → rollback gọn gàng. Lỗi LLM xảy ra ở bước trước, không cần transaction. Lưu ý: **chi phí gọi LLM (token) không thể rollback** — đây là chi phí mua ngoài, không phải vấn đề của DB transaction. |
| **Bù trừ nhược điểm** | Thiếu "atomic toàn pipeline" giữa LLM và DB là không đáng kể, vì LLM call không có trạng thái DB cần bảo vệ. Nếu muốn chắc chắn tránh trùng email khi ghi, dùng **unique constraint** ở DB (đã có trên cột `email`) + `DataIntegrityViolationException` — rollback cục bộ vẫn an toàn. |
| **Kết luận** | **Quy tắc vàng:** giữ transaction **càng ngắn càng tốt**, không bao giờ gói network I/O (LLM) bên trong. Tách bước ngoài mạng và bước DB ra các transaction riêng biệt. |

### Bảng so sánh tổng hợp

| Tiêu chí | LLM trong TX | LLM ngoài TX |
|---|---|---|
| Thời gian giữ kết nối pool | 15–30s | vài ms |
| Chịu tải đồng thời cao | Kém (cạn pool) | Tốt |
| Rollback khi LLM lỗi | "Có" nhưng vô nghĩa (không có ghi DB) | Không cần |
| Rollback khi INSERT lỗi | Có | Có (transaction riêng) |
| Khóa DB kéo dài | Có | Không |
| **Khuyến nghị** | ✗ | ✓ |
