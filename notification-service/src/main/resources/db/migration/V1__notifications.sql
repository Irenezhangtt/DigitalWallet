CREATE TABLE processed_event(event_id varchar(36) PRIMARY KEY, processed_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE notification (
 id varchar(36) PRIMARY KEY, seq bigserial UNIQUE, event_id varchar(36) NOT NULL,
 user_id varchar(36) NOT NULL, type varchar(50) NOT NULL, text varchar(500) NOT NULL,
 reference_id varchar(36) NOT NULL, is_read boolean NOT NULL DEFAULT false, created_at timestamptz NOT NULL,
 UNIQUE(event_id,user_id)
);
CREATE INDEX notification_page ON notification(user_id,seq DESC);
