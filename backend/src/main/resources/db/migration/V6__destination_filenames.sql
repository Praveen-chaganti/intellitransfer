ALTER TABLE contract_route ADD COLUMN filename_pattern TEXT;
ALTER TABLE delivery ADD COLUMN object_name TEXT;

UPDATE delivery d
SET object_name = d.id::text || '-' || r.filename || CASE WHEN rt.encryption_key IS NULL THEN '' ELSE '.pgp' END
FROM file_run r
JOIN contract_route rt ON rt.registration_id=r.registration_id AND rt.version=r.version
WHERE r.id=d.run_id AND rt.endpoint_id=d.endpoint_id;
