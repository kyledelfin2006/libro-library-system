-- Makes the audit trail append-only for the application. The API only ever inserts audit events, so any UPDATE or
-- DELETE is either a bug or someone covering their tracks: refuse both at the database, whatever role connects.
-- A deliberate retention purge must be run by the database owner as a reviewed change that disables this trigger
-- inside one transaction (ALTER TABLE audit_event DISABLE TRIGGER audit_event_append_only ... ENABLE TRIGGER ...).
CREATE FUNCTION audit_event_reject_change() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'audit_event is append-only: % is not allowed', TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER audit_event_append_only
    BEFORE UPDATE OR DELETE ON audit_event
    FOR EACH ROW EXECUTE FUNCTION audit_event_reject_change();

-- Row triggers do not fire for TRUNCATE, so refuse that too.
CREATE TRIGGER audit_event_no_truncate
    BEFORE TRUNCATE ON audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION audit_event_reject_change();
