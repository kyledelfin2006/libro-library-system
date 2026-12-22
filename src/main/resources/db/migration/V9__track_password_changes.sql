-- Records when an account's password last changed (owner change or staff reset). Bearer tokens issued before this
-- instant are rejected, so a password change or reset ends every earlier session. NULL means no change since V9.
ALTER TABLE users
    ADD COLUMN password_changed_at TIMESTAMP WITH TIME ZONE;
