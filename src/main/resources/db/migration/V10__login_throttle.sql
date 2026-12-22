-- Per-account sign-in failure tracking. Rows are keyed by the submitted university ID whether or not an account
-- exists, so throttling never reveals which IDs are registered. A successful sign-in deletes the row, and a scheduled
-- purge removes rows whose window and block have both passed.
CREATE TABLE login_throttle (
    university_id VARCHAR(9) PRIMARY KEY,
    failures INTEGER NOT NULL CHECK (failures > 0),
    first_failure_at TIMESTAMP WITH TIME ZONE NOT NULL,
    blocked_until TIMESTAMP WITH TIME ZONE
);
