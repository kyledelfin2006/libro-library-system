-- Counts each account's password changes (owner change or staff reset). Every access token records the count it was
-- issued under, and a token whose count no longer matches is rejected, so a change or reset ends every earlier session
-- exactly, with no clock comparison. Existing accounts start at 0, which tokens without the claim also mean.
ALTER TABLE users
    ADD COLUMN password_version INTEGER NOT NULL DEFAULT 0;
