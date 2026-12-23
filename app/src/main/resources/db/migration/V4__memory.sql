-- 장기 기억 (docs/design/memory-skills-design.md 4장). target: user(사용자 정보), memory(메모)
CREATE TABLE memory_entry (
    pid        BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id    VARCHAR(50)  NOT NULL,
    target     VARCHAR(10)  NOT NULL,
    content    VARCHAR(300) NOT NULL,
    create_dt  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    dt_up      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_memory_user_target (user_id, target, pid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
