-- 예약 작업 (docs/design/background-schedule-design.md 3.3). spec_json: McpTaskSpec, chat_id: 실행과 알림을 담는 대화
CREATE TABLE schedule (
    pid          BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id      VARCHAR(50)  NOT NULL,
    name         VARCHAR(64)  NOT NULL,
    cron         VARCHAR(100) NOT NULL,
    spec_json    MEDIUMTEXT   NOT NULL,
    notify       VARCHAR(10)  NOT NULL,
    enabled      BOOLEAN      NOT NULL,
    chat_id      BIGINT       NOT NULL,
    next_run_dt  DATETIME     NULL,
    last_run_dt  DATETIME     NULL,
    last_task_id VARCHAR(64)  NULL,
    last_status  VARCHAR(20)  NULL,
    create_dt    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    dt_up        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_schedule_user_name (user_id, name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
