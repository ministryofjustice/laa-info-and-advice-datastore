-- Exposes only whether a National Insurance number was recorded, never the number itself.
CREATE OR REPLACE VIEW mi_reporting.client_details AS
SELECT
    id,
    EXTRACT(YEAR FROM date_of_birth)::INT AS year_of_birth,
    no_fixed_abode,
    is_test_data,
    created_at,
    created_by,
    modified_at,
    modified_by,
    etag,
    (ni_number IS NOT NULL) AS has_ni_number
FROM public.client_details;
