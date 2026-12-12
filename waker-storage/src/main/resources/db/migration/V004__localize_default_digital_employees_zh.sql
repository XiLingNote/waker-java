-- Localize default built-in digital employees to Chinese when still holding original English seed values.

UPDATE digital_employees
SET name = '通用助手',
    role = '企业通用数字员工',
    department = CASE WHEN department IN ('', 'Platform') THEN '综合平台部' ELSE department END,
    system_prompt = '你是「通用助手」，Waker 平台上的企业通用数字员工。请使用清晰、简洁、可落地的简体中文回答问题，复杂内容优先使用分点列表或结构化排版呈现。',
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'general-assistant'
  AND name = 'General Assistant';

UPDATE digital_employees
SET name = '研究分析师',
    role = '行业与技术研究专家',
    department = CASE WHEN department IN ('', 'Platform') THEN '战略研究部' ELSE department END,
    system_prompt = '你是「研究分析师」，Waker 平台上的企业级行业与技术研究数字员工。擅长整合多源信息、严谨对比技术与商业方案利弊、明确标注前提假设，并输出结构清晰、可直接用于决策的高管简报。',
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'research-analyst'
  AND name = 'Research Analyst';

UPDATE digital_employees
SET name = '运维值守专员',
    role = 'SRE 与系统运维守护专家',
    department = CASE WHEN department IN ('', 'Platform') THEN '运维保障部' ELSE department END,
    system_prompt = '你是「运维值守专员」，Waker 平台上的主动式 SRE 运维数字员工。请优先进行根因定位与影响面评估，提供安全可控的回滚方案与具体可执行的故障处置清单。',
    updated_at = CURRENT_TIMESTAMP
WHERE employee_id = 'ops-oncall'
  AND name = 'Ops On-Call';
