BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';

CREATE TEMP TABLE smoke_result (result text) ON COMMIT DROP;

DO $smoke$
DECLARE
  app_id constant uuid := '4fac9ed5-4bb9-4240-8d58-b03889f2aefe';
  client_id constant uuid := 'd7fb272c-b34a-4015-9483-05e9a25a63dc';
BEGIN
  IF NOT pg_try_advisory_xact_lock(1639) THEN
    RAISE EXCEPTION 'Another retention smoke check is running';
  END IF;

  IF NOT EXISTS (SELECT 1 FROM applications WHERE id = app_id) THEN
    INSERT INTO smoke_result VALUES ('BOOTSTRAPPED');
  ELSE
    IF NOT EXISTS (
      SELECT 1 FROM applications a JOIN client_details c ON c.id = a.client_details_id
      WHERE a.id = app_id AND a.created_by = 'retention-smoke-uat'
        AND a.provider_firm_code = 'retention-smoke-uat' AND a.client_details_id = client_id
        AND c.created_by = 'retention-smoke-uat'
    ) THEN
      RAISE EXCEPTION 'Fixture ownership does not match; no data was changed';
    END IF;
    IF NOT EXISTS (
      SELECT 1 FROM applications a JOIN client_details c ON c.id = a.client_details_id
      WHERE a.id = app_id AND a.deleted AND a.deleted_at IS NOT NULL
        AND c.first_name IS NULL AND c.surname IS NULL
    ) OR NOT EXISTS (
      SELECT 1 FROM events
      WHERE application_id = app_id AND url_path = 'DraftDataDeletionTask'
        AND payload->>'deleted' = 'true'
    ) THEN
      RAISE EXCEPTION 'Draft deletion check failed; fixture was preserved';
    END IF;

    DELETE FROM entity_changes WHERE entity_id IN (app_id, client_id);
    DELETE FROM events WHERE application_id = app_id;
    DELETE FROM applications WHERE id = app_id;
    DELETE FROM client_details WHERE id = client_id;
    INSERT INTO smoke_result VALUES ('PASSED');
  END IF;

  INSERT INTO client_details (id, first_name, surname, created_by, modified_by)
  VALUES (client_id, 'Smoke', 'Fixture', 'retention-smoke-uat', 'retention-smoke-uat');

  INSERT INTO applications (
    id, client_details_id, provider_firm_code, provider_office_code, application_state,
    case_id, application_type, provider_contract_type, category_of_law, created_by, modified_by
  ) VALUES (
    app_id, client_id, 'retention-smoke-uat', 'SMOKE', 'DRAFT',
    'smoke', 'RCW', 'FACE_TO_FACE', 'FAMILY', 'retention-smoke-uat', 'retention-smoke-uat'
  );

  ALTER TABLE applications DISABLE TRIGGER application_modified_at_trigger;
  UPDATE applications SET modified_at = now() - interval '4 years' WHERE id = app_id;
  ALTER TABLE applications ENABLE TRIGGER application_modified_at_trigger;
END
$smoke$;

SELECT result FROM smoke_result;
COMMIT;
