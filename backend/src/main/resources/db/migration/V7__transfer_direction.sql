ALTER TABLE file_registration ADD COLUMN direction TEXT CHECK (direction IN ('INBOUND','OUTBOUND'));
