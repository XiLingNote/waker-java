-- Seed out-of-the-box allowed_tools_json and skills_json for built-in default digital employees.
-- Only populates empty defaults ('', '[]') and never overwrites admin-customized capabilities.
-- Compatible with PostgreSQL 15+ and H2 (MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE).

UPDATE digital_employees
SET allowed_tools_json = CASE
        WHEN allowed_tools_json IN ('', '[]')
            THEN '["filesystem","bash","web","knowledge","memory","media","parallel-search"]'
        ELSE allowed_tools_json
    END,
    skills_json = CASE
        WHEN skills_json IN ('', '[]')
            THEN '["deep-research","data-analysis","chart-visualization","ppt-generation","image-generation","newsletter-generation","dingtalk-cli"]'
        ELSE skills_json
    END,
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'general-assistant'
  AND (allowed_tools_json IN ('', '[]') OR skills_json IN ('', '[]'));

UPDATE digital_employees
SET allowed_tools_json = CASE
        WHEN allowed_tools_json IN ('', '[]')
            THEN '["filesystem","bash","web","knowledge","memory","media","parallel-search"]'
        ELSE allowed_tools_json
    END,
    skills_json = CASE
        WHEN skills_json IN ('', '[]')
            THEN '["deep-research","systematic-literature-review","github-deep-research","consulting-analysis","data-analysis","chart-visualization","image-generation"]'
        ELSE skills_json
    END,
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'research-analyst'
  AND (allowed_tools_json IN ('', '[]') OR skills_json IN ('', '[]'));

UPDATE digital_employees
SET allowed_tools_json = CASE
        WHEN allowed_tools_json IN ('', '[]')
            THEN '["filesystem","bash","knowledge","memory","dingtalk-cli"]'
        ELSE allowed_tools_json
    END,
    skills_json = CASE
        WHEN skills_json IN ('', '[]')
            THEN '["code-documentation","dingtalk-cli"]'
        ELSE skills_json
    END,
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'ops-oncall'
  AND (allowed_tools_json IN ('', '[]') OR skills_json IN ('', '[]'));
