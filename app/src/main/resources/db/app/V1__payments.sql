CREATE TABLE payments (
 payment_id varchar(64) PRIMARY KEY CHECK (length(payment_id)>0),
 amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000),
 currency varchar(3) NOT NULL CHECK (currency='EUR'),
 state varchar(16) NOT NULL DEFAULT 'pending' CHECK (state IN ('pending','settled'))
);
CREATE TABLE credits (
 id bigserial PRIMARY KEY,
 payment_id varchar(64) NOT NULL REFERENCES payments(payment_id),
 provider_ref varchar(64) NOT NULL CHECK (length(provider_ref)>0),
 amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000),
 source varchar(24) NOT NULL CHECK (source IN ('webhook','reconciliation')),
 created_at timestamptz NOT NULL DEFAULT now(),
 CONSTRAINT one_credit_per_payment UNIQUE (payment_id),
 CONSTRAINT one_credit_per_provider_ref UNIQUE (provider_ref)
);
CREATE TABLE webhook_receipts (
 event_id varchar(64) PRIMARY KEY CHECK (length(event_id)>0),
 business_body jsonb NOT NULL,
 result varchar(24) NOT NULL CHECK (result IN ('credited','already_credited','exception')),
 received_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE exceptions (
 observation_key varchar(64) PRIMARY KEY,
 reason varchar(64) NOT NULL,
 payment_id varchar(64) NOT NULL,
 provider_ref varchar(64) NOT NULL,
 event_id varchar(64),
 amount_minor bigint NOT NULL,
 currency varchar(3) NOT NULL,
 created_at timestamptz NOT NULL DEFAULT now()
);
