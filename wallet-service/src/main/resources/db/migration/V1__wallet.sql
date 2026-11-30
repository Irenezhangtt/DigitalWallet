CREATE TABLE account (
 id varchar(36) PRIMARY KEY, seq bigserial UNIQUE, kind varchar(20) NOT NULL,
 user_id varchar(36) UNIQUE, username varchar(20) UNIQUE, display_name varchar(50),
 balance bigint NOT NULL DEFAULT 0, entry_sequence bigint NOT NULL DEFAULT 0,
 created_at timestamptz NOT NULL DEFAULT now(),
 CONSTRAINT nonnegative_balance CHECK (kind='EXTERNAL_BANK' OR balance>=0),
 CONSTRAINT account_kind CHECK(kind IN ('WALLET','EXTERNAL_BANK','PAYOUT_HOLD')),
 CONSTRAINT wallet_owner CHECK ((kind='WALLET')=(user_id IS NOT NULL))
);
INSERT INTO account(id,kind) VALUES ('EXTERNAL_BANK','EXTERNAL_BANK'),('PAYOUT_HOLD','PAYOUT_HOLD');
CREATE TABLE ledger_entry (
 id varchar(36) PRIMARY KEY, posting_id varchar(36) NOT NULL, account_id varchar(36) NOT NULL REFERENCES account(id),
 sequence bigint NOT NULL, amount bigint NOT NULL CHECK(amount<>0), balance_after bigint NOT NULL,
 type varchar(30) NOT NULL, reference_id varchar(36) NOT NULL, reference_type varchar(20) NOT NULL,
 counterparty_id varchar(36), counterparty_name varchar(50), note varchar(140), created_at timestamptz NOT NULL DEFAULT now(),
 UNIQUE(account_id,sequence)
);
CREATE INDEX ledger_posting ON ledger_entry(posting_id);
CREATE INDEX ledger_wallet_page ON ledger_entry(account_id,sequence DESC);
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'Ledger entries are immutable'; END $$;
CREATE TRIGGER immutable_ledger BEFORE UPDATE OR DELETE ON ledger_entry FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE FUNCTION balanced_posting() RETURNS trigger LANGUAGE plpgsql AS $$
 BEGIN IF (SELECT coalesce(sum(amount),0) FROM ledger_entry WHERE posting_id=NEW.posting_id)<>0 THEN
 RAISE EXCEPTION 'Unbalanced posting'; END IF; RETURN NULL; END $$;
CREATE CONSTRAINT TRIGGER check_posting AFTER INSERT ON ledger_entry DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION balanced_posting();
CREATE TABLE transfer (
 id varchar(36) PRIMARY KEY, from_wallet_id varchar(36) NOT NULL REFERENCES account(id),
 to_wallet_id varchar(36) NOT NULL REFERENCES account(id), amount bigint NOT NULL CHECK(amount>0),
 note varchar(140), status varchar(20) NOT NULL CHECK(status='COMPLETED'), created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE operation (
 id varchar(36) PRIMARY KEY, seq bigserial UNIQUE, wallet_id varchar(36) NOT NULL REFERENCES account(id),
 type varchar(20) NOT NULL CHECK(type IN ('DEPOSIT','WITHDRAWAL')), amount bigint NOT NULL CHECK(amount>0),
 status varchar(20) NOT NULL CHECK(status IN ('PENDING','SUCCEEDED','FAILED')), failure_reason varchar(255),
 limit_day date NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), completed_at timestamptz,
 next_attempt_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX operation_pending ON operation(next_attempt_at) WHERE status='PENDING';
CREATE INDEX operation_wallet_page ON operation(wallet_id,type,seq DESC);
CREATE FUNCTION terminal_operation() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN
 IF OLD.status<>'PENDING' AND NEW IS DISTINCT FROM OLD THEN RAISE EXCEPTION 'Final operation is immutable'; END IF;
 RETURN NEW; END $$;
CREATE TRIGGER final_operation BEFORE UPDATE ON operation FOR EACH ROW EXECUTE FUNCTION terminal_operation();
CREATE TABLE daily_usage (
 wallet_id varchar(36) NOT NULL REFERENCES account(id), day date NOT NULL, amount bigint NOT NULL CHECK(amount>=0), PRIMARY KEY(wallet_id,day)
);
CREATE TABLE idempotency (
 user_id varchar(36) NOT NULL, endpoint varchar(50) NOT NULL, key varchar(64) NOT NULL,
 request_hash varchar(64) NOT NULL, response_status int NOT NULL, response_body text NOT NULL,
 location varchar(150) NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY(user_id,endpoint,key)
);
CREATE TABLE outbox (
 seq bigserial PRIMARY KEY, event_id varchar(36) NOT NULL UNIQUE, aggregate_id varchar(36) NOT NULL,
 body text NOT NULL, created_at timestamptz NOT NULL DEFAULT now(), sent_at timestamptz
);
CREATE INDEX outbox_unsent ON outbox(seq) WHERE sent_at IS NULL;
