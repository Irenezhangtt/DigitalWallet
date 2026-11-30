#!/bin/sh
set -eu
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  -v auth_password="$AUTH_DB_PASSWORD" -v wallet_password="$WALLET_DB_PASSWORD" -v notification_password="$NOTIFICATION_DB_PASSWORD" <<'SQL'
CREATE USER auth PASSWORD :'auth_password';
CREATE USER wallet PASSWORD :'wallet_password';
CREATE USER notification PASSWORD :'notification_password';
CREATE DATABASE auth OWNER auth;
CREATE DATABASE wallet OWNER wallet;
CREATE DATABASE notification OWNER notification;
REVOKE CONNECT ON DATABASE auth FROM PUBLIC;
REVOKE CONNECT ON DATABASE wallet FROM PUBLIC;
REVOKE CONNECT ON DATABASE notification FROM PUBLIC;
GRANT CONNECT ON DATABASE auth TO auth;
GRANT CONNECT ON DATABASE wallet TO wallet;
GRANT CONNECT ON DATABASE notification TO notification;
SQL
