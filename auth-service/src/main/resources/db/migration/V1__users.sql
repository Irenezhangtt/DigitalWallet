CREATE TABLE app_user (
    id varchar(36) PRIMARY KEY,
    username varchar(20) NOT NULL UNIQUE,
    display_name varchar(50) NOT NULL,
    password_hash varchar(255) NOT NULL,
    roles varchar(30) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
