ALTER TABLE chat
    ADD COLUMN title         VARCHAR(100) NULL,
    ADD COLUMN workspace_key VARCHAR(64)  NULL,
    ADD INDEX idx_chat_user_updated (user_id, dt_up);

-- 기존 대화 제목 백필: 첫 USER 메시지
UPDATE chat c
JOIN (SELECT m.mpid, m.json_text
      FROM chat_message m
      JOIN (SELECT mpid, MIN(seq) AS seq FROM chat_message WHERE role = 'USER' GROUP BY mpid) f
        ON f.mpid = m.mpid AND f.seq = m.seq) first_user ON first_user.mpid = c.pid
SET c.title = LEFT(JSON_UNQUOTE(JSON_EXTRACT(first_user.json_text, '$.text')), 100)
WHERE c.title IS NULL;
