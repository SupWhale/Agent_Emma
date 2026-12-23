CREATE TABLE chat (
    pid        BIGINT AUTO_INCREMENT PRIMARY KEY,
    dt_up      DATETIME,
    create_dt  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    user_id    VARCHAR(50) NOT NULL,
    INDEX idx_chat_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_message (
    pid        BIGINT AUTO_INCREMENT PRIMARY KEY,
    mpid       BIGINT NOT NULL,
    seq        INT NOT NULL,
    role       VARCHAR(20) NOT NULL,
    sender_id  VARCHAR(50),
    json_text  JSON NOT NULL,
    create_dt  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_chat_seq (mpid, seq),
    CONSTRAINT fk_chat_message_chat FOREIGN KEY (mpid) REFERENCES chat (pid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
