-- Wrong guesses made against a code, so it can stop working after a few.
ALTER TABLE password_reset_codes ADD COLUMN IF NOT EXISTS attempts INT NOT NULL DEFAULT 0;
