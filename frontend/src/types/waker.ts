export type WorkspaceMode = 'console' | 'research';

export type ResearchSubViewKey =
  | 'chat'
  | 'projects'
  | 'schedules'
  | 'memory'
  | 'capabilities';

export type NavViewKey =
  | 'dashboard'
  | 'chat'
  | 'workspace'
  | 'employees'
  | 'signals'
  | 'approvals'
  | 'teams'
  | 'capabilities';

export interface UserPreferences {
  notification_enabled?: boolean | null;
  model_name?: string | null;
  mode?: string | null;
  reasoning_effort?: string | null;
  locale?: string | null;
}

export interface SetupStatus {
  initialized: boolean;
  allow_registration: boolean;
  needs_setup: boolean;
  registration_enabled: boolean;
}

export interface AuthUser {
  id: string;
  username: string;
  email: string;
  role: string;
  system_role: string;
  needs_setup: boolean;
  disabled: boolean;
  oauth_provider?: string | null;
  is_active: boolean;
  created_at: string;
}

export interface AuthSession {
  access_token: string;
  token_type: string;
  user: AuthUser;
}

export interface PatItem {
  id: string;
  name: string;
  token_prefix: string;
  scopes: string[];
  last_used_at?: string | null;
  expires_at?: string | null;
  revoked_at?: string | null;
  created_at: string;
}

export interface FeaturesInfo {
  auth_enabled: boolean;
  allow_registration: boolean;
  default_model: string;
  llm_base_url: string;
  agui: boolean;
  digital_employees: boolean;
  proactive_signals: boolean;
  im_channels: boolean;
  hitl_approvals: boolean;
  team_collaboration: boolean;
  studio_enabled: boolean;
}

export interface HealthInfo {
  status: string;
  service: string;
  ready?: boolean;
  availableLlmPermits: number;
  activeLlmCalls: number;
  defaultModel: string;
  traceId?: string;
}

export interface ModelInfo {
  name: string;
  display_name: string;
  provider: string;
  supports_thinking: boolean;
  supports_vision: boolean;
  context_window: number;
  is_default: boolean;
}

export interface ResolvedModelInfo {
  model_name: string;
  display_name: string;
  provider: string;
  supports_thinking: boolean;
  supports_vision: boolean;
  thinking_enabled: boolean;
  llm_base_url: string;
}

export interface InputPolishResult {
  original: string;
  polished: string;
  changed: boolean;
  model: string;
  fallback: boolean;
}

export interface DigitalEmployee {
  employee_id: string;
  id: string;
  employee_no?: string | null;
  name: string;
  role: string;
  department?: string;
  system_prompt: string;
  model?: string | null;
  skills: string[];
  allowed_tools: string[];
  interrupt_on: string[];
  workspace_dir?: string | null;
  max_steps: number;
  enabled: boolean;
  status: 'active' | 'disabled' | string;
  is_default: boolean;
  agui_endpoint: string;
  metadata?: Record<string, unknown>;
}

export interface ProjectRecord {
  id: string;
  name: string;
  description: string;
  instructions: string;
  presentation?: Record<string, unknown>;
  status: 'active' | 'archived' | string;
  memory_enabled: boolean;
  created_at: string;
  updated_at: string;
}

export interface ProjectConfig {
  instructions_max_bytes: number;
  trash_retention_days: number;
}

export interface ProjectDocument {
  id: string;
  name: string;
  size_bytes: number;
  sha256: string;
  mime_type?: string;
  source_thread_id?: string | null;
  source_kind?: string | null;
  source_name?: string | null;
  created_at: string;
  updated_at: string;
  summary?: string | null;
  content_missing?: boolean;
  trashed_at?: string;
  trash_origin?: { project_id: string; project_name: string } | null;
}

export interface ProjectThreadMeta {
  thread_id: string;
  display_name?: string | null;
  created_at: string;
  updated_at: string;
  metadata?: Record<string, unknown>;
}

export interface MemoryItem {
  id: string;
  user_id?: string;
  agent_name?: string;
  project_id?: string | null;
  scope?: string;
  fact_text: string;
  confidence?: number;
  correction_boost?: number;
  half_life_days?: number;
  last_accessed_at?: string;
  created_at: string;
  updated_at?: string;
  content?: string;
}

export interface UploadLimits {
  max_files: number;
  max_file_size: number;
  max_total_size: number;
}

export interface UploadFileInfo {
  filename: string;
  size: number;
  path?: string;
  virtual_path?: string;
  artifact_url?: string;
  markdown_file?: string;
}

export interface RunFeedbackRecord {
  id: string;
  run_id: string;
  thread_id: string;
  user_id: string;
  message_id?: string | null;
  rating: number;
  comment?: string | null;
  created_at: string;
  updated_at: string;
}

export interface RunFeedbackListResponse {
  items: RunFeedbackRecord[];
  total: number;
}

export interface RunFeedbackStats {
  run_id: string;
  total: number;
  positive: number;
  negative: number;
}

export interface ArtifactItem {
  path: string;
  filename?: string;
  name?: string;
  size: number;
  url: string;
  mime_type?: string;
  sha256?: string;
  updated_at?: string;
}

export interface PromoteFromThreadPayload {
  thread_id: string;
  kind?: 'artifact' | 'upload' | string;
  path: string;
}

export interface PromoteFromThreadResult {
  document: ProjectDocument;
  deduplicated: boolean;
}

export interface ShareRecord {
  id: string;
  share_token: string;
  thread_id: string;
  checkpoint_id?: string | null;
  seq: number;
  created_at: string;
  expires_at: string;
}

export interface PublicShareMessage {
  id: string;
  role: 'user' | 'assistant' | 'system' | 'tool' | string;
  name?: string;
  content: string;
}

export interface PublicShareSnapshot {
  title: string;
  messages: PublicShareMessage[];
  checkpoint_id?: string | null;
  seq: number;
  created_at: string;
  expires_at: string;
  artifacts: ArtifactItem[];
}

export interface SignalSource {
  id: string;
  user_id: string;
  project_id: string;
  employee_id: string;
  name: string;
  source_type: 'rss' | 'git' | 'web_diff' | 'webhook' | string;
  endpoint_url: string;
  config: Record<string, unknown>;
  cron_expr?: string | null;
  enabled: boolean;
  last_polled_at?: string | null;
  last_fingerprint?: string | null;
  created_at: string;
  updated_at: string;
}

export interface SignalIngestionResult {
  source_id: string;
  fetched_count: number;
  new_count: number;
  deduplicated_count: number;
  triggered_count: number;
  skipped_count: number;
  budget_exceeded_count: number;
  digest_ids: string[];
}

export interface SignalEvent {
  id: string;
  source_id: string;
  content_hash: string;
  title: string;
  url?: string | null;
  relevance_score?: number | null;
  gate_decision: string;
  gate_reason: string;
  session_id?: string | null;
  employee_id?: string | null;
  processed_at?: string | null;
  created_at: string;
}

export interface ProactiveDigest {
  id: string;
  user_id: string;
  project_id: string;
  employee_id: string;
  event_id?: string | null;
  session_id: string;
  title: string;
  summary_markdown: string;
  urgency: string;
  delivery_channel: string;
  delivery_status: string;
  delivered_at?: string | null;
  created_at: string;
  updated_at: string;
}

export interface ScheduledTask {
  id: string;
  user_id: string;
  thread_id?: string | null;
  name: string;
  schedule_type: 'cron' | 'once' | string;
  cron_expression: string;
  run_at?: string | null;
  timezone: string;
  prompt: string;
  stop_condition?: string | null;
  status: string;
  last_run_at?: string | null;
  next_run_at?: string | null;
  created_at: string;
  updated_at: string;
}

export interface ScheduledTaskRun {
  id: string;
  task_id: string;
  trigger_type: string;
  status: string;
  output_summary: string;
  error_message?: string | null;
  stop_triggered: boolean;
  started_at: string;
  finished_at?: string | null;
}

export interface ToolApproval {
  id: string;
  approval_id: string;
  session_id: string;
  run_id: string;
  employee_id: string;
  user_id: string;
  tool_call_id: string;
  tool_name: string;
  tool_args: Record<string, unknown>;
  risk_level: 'critical' | 'high' | 'medium' | 'low' | string;
  status: 'pending' | 'approved' | 'rejected' | 'expired' | string;
  decided_by?: string | null;
  decision_note?: string | null;
  expires_at?: string | null;
  decided_at?: string | null;
  created_at: string;
  updated_at: string;
}

export interface HitlExecutionOutcome {
  code: string;
  status: 'completed' | 'approval_required' | 'rejected' | string;
  session_id: string;
  run_id: string;
  employee_id: string;
  user_id: string;
  reply_text: string;
  tool_executed: boolean;
  decided_approval?: ToolApproval | null;
  pending_approvals: ToolApproval[];
}

export interface PeerReviewItem {
  verdict: 'APPROVED' | 'CHANGES_REQUESTED' | string;
  score: number;
  issues: string[];
  comment: string;
  reviewer_employee_id: string;
  review_session_id: string;
  round: number;
  reviewed_at: string;
}

export interface TeamSubtask {
  subtask_id: string;
  title: string;
  description: string;
  assignee_employee_id: string;
  reviewer_employee_id: string;
  status: string;
  depends_on: string[];
  sub_session_id?: string | null;
  output_summary: string;
  latest_review?: PeerReviewItem | null;
  review_history: PeerReviewItem[];
  review_rounds: number;
  order_index: number;
  started_at?: string | null;
  completed_at?: string | null;
}

export interface TeamHandoff {
  handoff_id: string;
  task_id: string;
  subtask_id: string;
  from_employee_id: string;
  to_employee_id: string;
  handoff_type: string;
  payload: Record<string, unknown>;
  created_at: string;
}

export interface TeamTimelineItem {
  timestamp: string;
  kind: string;
  actor: string;
  summary: string;
  details?: Record<string, unknown>;
}

export interface TeamTask {
  task_id: string;
  session_id: string;
  user_id: string;
  title: string;
  objective: string;
  coordinator_employee_id: string;
  status: string;
  summary: string;
  subtasks: TeamSubtask[];
  handoffs: TeamHandoff[];
  timeline: TeamTimelineItem[];
  created_at: string;
  updated_at: string;
}

export interface ChannelProviderInfo {
  provider: string;
  display_name?: string;
  auth_mode?: string;
  enabled?: boolean;
  configured?: boolean;
  running?: boolean;
  connected?: boolean;
  connectable?: boolean;
  unavailable_reason?: string | null;
  connection_status?: string;
  credential_values?: Record<string, string>;
  [key: string]: unknown;
}

export interface WechatQrSession {
  id: string;
  status:
    | 'pending'
    | 'scanned'
    | 'verification_required'
    | 'confirmed'
    | 'expired'
    | 'failed'
    | string;
  qrcode_content?: string | null;
  expires_in?: number | null;
  provider?: ChannelProviderInfo | null;
  error?: string | null;
}

export interface ChannelConnection {
  id: string;
  provider: string;
  status: string;
  external_account_id: string;
  external_account_name?: string | null;
  workspace_id?: string | null;
  workspace_name?: string | null;
  scopes?: string[];
  metadata?: Record<string, unknown>;
}

export interface SkillMetadata {
  name: string;
  description: string;
  license?: string;
  category?: string;
  version?: string;
  tags?: string[];
  source?: string;
  enabled: boolean;
}

export interface SkillDocument {
  metadata: SkillMetadata;
  body_markdown: string;
  auxiliary_files: string[];
}

export interface CustomSkillDiagnostic {
  name?: string;
  skill?: string;
  path?: string;
  level?: string;
  severity?: string;
  code?: string;
  message?: string;
  detail?: string;
  [key: string]: unknown;
}

export interface MemoryMarkdownResponse {
  agent_name: string;
  markdown: string;
}

export interface McpServer {
  name: string;
  scope: string;
  transport: string;
  enabled: boolean;
  url?: string;
  prefix_tool_names?: boolean;
  allow_tools?: string[];
  deny_tools?: string[];
  oauth_enabled?: boolean;
}

export interface McpHealthReport {
  server_name: string;
  owner_key?: string;
  status: string;
  healthy: boolean;
  reconnect_attempts?: number;
  tool_count: number;
  message?: string;
  detail?: string;
  checked_at?: string;
}

export interface RemoteThreadItem {
  thread_id: string;
  title: string;
  employee_id: string;
  project_id?: string | null;
  last_message_preview?: string;
  created_at: string;
  updated_at: string;
}

export interface UpsertThreadPayload {
  title?: string;
  employee_id?: string;
  project_id?: string | null;
  last_message_preview?: string;
}

export interface LocalThreadItem {
  threadId: string;
  title: string;
  employeeId: string;
  projectId?: string;
  lastMessagePreview?: string;
  updatedAt: string;
  messages: ChatTimelineMessage[];
}

export interface ChatToolCall {
  id: string;
  name: string;
  args: string;
  result?: string;
  finished?: boolean;
}

export interface ChatTimelineMessage {
  id: string;
  role: 'user' | 'assistant' | 'system';
  content: string;
  reasoning?: string;
  toolCalls?: ChatToolCall[];
  runId?: string;
  ts: string;
  pendingApprovals?: ToolApproval[];
  feedbackRating?: number;
  feedbackComment?: string;
}
