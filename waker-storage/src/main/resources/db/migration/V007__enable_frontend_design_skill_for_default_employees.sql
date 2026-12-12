-- Enable built-in frontend-design skill for default general-assistant and research-analyst employees
-- when not already present. Preserves any admin-customized skills.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

UPDATE digital_employees
SET skills_json = CASE
        WHEN skills_json IS NULL OR TRIM(skills_json) IN ('', '[]')
            THEN '["frontend-design"]'
        WHEN TRIM(skills_json) LIKE '%]'
            THEN SUBSTRING(TRIM(skills_json), 1, LENGTH(TRIM(skills_json)) - 1) || ',"frontend-design"]'
        ELSE skills_json
    END,
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id IN ('general-assistant', 'research-analyst')
  AND (skills_json IS NULL OR skills_json NOT LIKE '%"frontend-design"%');
