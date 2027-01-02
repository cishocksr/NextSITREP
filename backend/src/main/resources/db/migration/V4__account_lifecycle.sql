-- Legacy users retain login access. Only an explicit ownership proof can establish verification.
ALTER TABLE users ADD COLUMN email_verified boolean NOT NULL DEFAULT false;
ALTER TABLE users ADD COLUMN disabled boolean NOT NULL DEFAULT false;
ALTER TABLE users ADD COLUMN session_version bigint NOT NULL DEFAULT 0 CHECK (session_version >= 0);
