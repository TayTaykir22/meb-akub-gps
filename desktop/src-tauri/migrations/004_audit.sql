BEGIN IMMEDIATE;
ALTER TABLE sync_deletions ADD COLUMN outcome TEXT NOT NULL DEFAULT 'pending'
 CHECK(outcome IN ('pending','retrying','failed_auth','synced','already_absent'));
ALTER TABLE sync_deletions ADD COLUMN error_detail TEXT;
ALTER TABLE sync_deletions ADD COLUMN changed_ms INTEGER;
UPDATE sync_deletions SET outcome=CASE status WHEN 'failed' THEN 'retrying' ELSE status END,
 changed_ms=deleted_at_ms;
CREATE TABLE deletion_audit_log(
 audit_id INTEGER PRIMARY KEY AUTOINCREMENT,
 job_id INTEGER NOT NULL REFERENCES sync_deletions(id),
 room_hash TEXT NOT NULL, entity_type TEXT NOT NULL, entity_id TEXT NOT NULL,
 firebase_path TEXT NOT NULL, actor TEXT NOT NULL, backup_path TEXT NOT NULL,
 status TEXT NOT NULL CHECK(status IN ('pending','retrying','failed_auth','synced','already_absent')),
 error_detail TEXT, created_at_ms INTEGER NOT NULL, synced_at_ms INTEGER,
 deleted_at_ms INTEGER NOT NULL, retry_count INTEGER NOT NULL
);
CREATE INDEX audit_room ON deletion_audit_log(room_hash,audit_id);
CREATE INDEX audit_job ON deletion_audit_log(job_id,audit_id);
-- v3 did not record when a job completed. Preserve the unknown time.
INSERT INTO deletion_audit_log SELECT NULL,id,room_hash,entity_type,entity_id,firebase_path,actor,backup,
 outcome,error_detail,deleted_at_ms,NULL,deleted_at_ms,retry_count FROM sync_deletions;
CREATE TRIGGER audit_enqueue AFTER INSERT ON sync_deletions BEGIN
 INSERT INTO deletion_audit_log VALUES(NULL,NEW.id,NEW.room_hash,NEW.entity_type,NEW.entity_id,
 NEW.firebase_path,NEW.actor,NEW.backup,'pending',NULL,NEW.deleted_at_ms,NULL,NEW.deleted_at_ms,0);
END;
CREATE TRIGGER audit_progress AFTER UPDATE OF outcome ON sync_deletions BEGIN
 INSERT INTO deletion_audit_log VALUES(NULL,NEW.id,NEW.room_hash,NEW.entity_type,NEW.entity_id,
 NEW.firebase_path,NEW.actor,NEW.backup,NEW.outcome,NEW.error_detail,NEW.changed_ms,
 CASE WHEN NEW.status='synced' THEN NEW.changed_ms END,NEW.deleted_at_ms,NEW.retry_count);
END;
CREATE TRIGGER keep_audit BEFORE DELETE ON deletion_audit_log BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
CREATE TRIGGER lock_audit BEFORE UPDATE ON deletion_audit_log BEGIN SELECT RAISE(ABORT,'Silme günlüğü korunuyor'); END;
PRAGMA user_version=4;
COMMIT;