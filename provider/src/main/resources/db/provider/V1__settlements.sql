CREATE TABLE settlements (
 seq bigserial PRIMARY KEY,
 provider_ref varchar(64) NOT NULL UNIQUE,
 payment_id varchar(64) NOT NULL,
 amount_minor bigint NOT NULL CHECK (amount_minor BETWEEN 1 AND 1000000000),
 currency varchar(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$')
);
