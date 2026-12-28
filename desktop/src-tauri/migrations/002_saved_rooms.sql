BEGIN IMMEDIATE;

-- Only removing an inactive DRILL parent can start a purge. While a parent
-- exists its event journal and audit trail remain append-only in both modes.
DROP TRIGGER protect_rooms;
DROP TRIGGER protect_events;
DROP TRIGGER protect_audit;

CREATE TRIGGER protect_rooms BEFORE DELETE ON rooms
WHEN OLD.mode IS NOT 'DRILL' OR EXISTS (
    SELECT 1 FROM settings WHERE k='room' AND v=OLD.hash
)
BEGIN
    SELECT RAISE(ABORT, 'Oda korunuyor');
END;

CREATE TRIGGER protect_events BEFORE DELETE ON events
WHEN EXISTS (SELECT 1 FROM rooms WHERE hash=OLD.room)
BEGIN
    SELECT RAISE(ABORT, 'Kayıt korunuyor');
END;

CREATE TRIGGER protect_audit BEFORE DELETE ON audit
WHEN EXISTS (SELECT 1 FROM rooms WHERE hash=OLD.room)
  OR NOT EXISTS (SELECT 1 FROM events WHERE seq=OLD.event AND room=OLD.room)
BEGIN
    SELECT RAISE(ABORT, 'Denetim kaydı korunuyor');
END;

-- SQLite checks non-deferred NO ACTION references at statement end.
-- The parent is gone here, and all cleanup is part of that same statement.
CREATE TRIGGER purge_saved_drill AFTER DELETE ON rooms
WHEN OLD.mode='DRILL'
BEGIN
    DELETE FROM outbox WHERE event IN (SELECT seq FROM events WHERE room=OLD.hash);
    DELETE FROM audit WHERE room=OLD.hash;
    DELETE FROM links WHERE room=OLD.hash;
    DELETE FROM events WHERE room=OLD.hash;
END;
PRAGMA user_version=2;
COMMIT;
