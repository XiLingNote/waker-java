export type WorkspaceMode = 'console' | 'research';

export type AgentSessionMode = 'flash' | 'thinking' | 'pro' | 'ultra';

export type ReasoningEffort = 'minimal' | 'low' | 'medium' | 'high';

export type ToolApprovalMode = 'ask' | 'auto' | 'full';

export type ThemePreference = 'system' | 'light' | 'dark';

export type ResearchSubViewKey =
  | 'chat'
  | 'projects'
  | 'schedules'
  | 'memory'
  | 'capabilities'
  | 'usage';

export type NavViewKey =
  | 'dashboard'
  | 'chat'
  | 'workspace'
  | 'employees'
  | 'signals'
  | 'approvals'
  | 'teams'
  | 'capabilities'
  | 'usage';

export type TokenUsagePreset = 'off' | 'summary' | 'per_turn' | 'debug';

export interface UserPreferences {
  notification_enabled?: boolean | null;
  model_name?: string | null;
  mode?: AgentSessionMode | null;
  reasoning_effort?: ReasoningEffort | null;
  locale?: string | null;
  workspace_mode?: WorkspaceMode | null;
  theme?: ThemePreference | null;
}

export interface RevokeSessionGrantsResult {
  session_id: string;
  revoked_count: number;
  status: string;
}

export interface SetupStatus {
  initialized: boolean;
  allow_registration: boolean;
  needs_setup: boolean;
  registration_enabled: boolean;
  bootstrap_token_required?: boolean;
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

export interface AdminUserItem {
  id: string;
  username: string;
  email: string;
  role: string;
  system_role?: string;
  is_active: boolean;
  disabled?: boolean;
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
  llm_mock_enabled?: boolean;
  agui: boolean;
  digital_employees: boolean;
  proactive_signals: boolean;
  scheduler_enabled?: boolean;
  proactive_im_dispatch_enabled?: boolean;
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

export interface MemoryExportItem {
  id?: string;
  agent_name?: string;
  fact_text: string;
  confidence?: number;
  correction_boost?: number;
  half_life_days?: number;
  metadata?: Record<string, unknown>;
  last_accessed_at?: string;
  created_at?: string;
  updated_at?: string;
}

export interface MemoryExportBackup {
  version: number;
  exported_at: string;
  user_id?: string;
  agent_name: string;
  count: number;
  items: MemoryExportItem[];
  facts?: MemoryExportItem[];
}

export interface MemoryImportPayload {
  mode: 'replace' | 'merge';
  agent_name?: string;
  items: Array<{
    agent_name?: string;
    fact_text: string;
    confidence?: number;
    correction_boost?: number;
    half_life_days?: number;
    metadata?: Record<string, unknown>;
  }>;
}

export interface MemoryImportResult {
  status: string;
  mode: 'replace' | 'merge' | string;
  deleted_count: number;
  imported_count: number;
  total_count: number;
  items: MemoryItem[];
}

export interface MemoryClearResult {
  status: string;
  deleted_count: number;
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
  relevance_threshold?: number;
  delivery_channel?: string;
  delivery_target?: string | null;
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
  source_name?: string | null;
  content_hash: string;
  title: string;
  url?: string | null;
  relevance_score?: number | null;
  relevance_threshold?: number;
  gate_decision: string;
  gate_reason: string;
  digest_id?: string | null;
  session_id?: string | null;
  employee_id?: string | null;
  processed_at?: string | null;
  created_at: string;
}

export interface OutboxRecord {
  id: string;
  user_id: string;
  task_id?: string | null;
  digest_id?: string | null;
  title?: string | null;
  channel_type: string;
  delivery_target?: string | null;
  status: 'pending' | 'sent' | 'failed' | 'dead_letter' | string;
  retry_count: number;
  max_retries: number;
  last_error?: string | null;
  delivery_receipt?: string | null;
  delivered_at?: string | null;
  created_at: string;
  updated_at: string;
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

export interface GenerateDigestActionResult {
  event_id?: string | null;
  digest_id: string;
  session_id: string;
  delivery_channel: string;
  delivery_target?: string | null;
  outbox_id?: string | null;
  outbox_status?: string | null;
  delivery_receipt?: string | null;
  last_error?: string | null;
  merged_event_ids?: string[];
  digest?: ProactiveDigest;
  outbox?: OutboxRecord | null;
}

export type ScheduledTaskScheduleType = 'cron' | 'interval' | 'once';

export interface ScheduledTask {
  id: string;
  user_id: string;
  thread_id?: string | null;
  name: string;
  schedule_type: ScheduledTaskScheduleType | string;
  cron_expression: string;
  run_at?: string | null;
  interval_seconds?: number | null;
  timezone: string;
  prompt: string;
  stop_condition?: string | null;
  max_runs?: number | null;
  end_at?: string | null;
  run_count?: number;
  notification_config?: Record<string, unknown>;
  status: string;
  last_run_at?: string | null;
  next_run_at?: string | null;
  created_at: string;
  updated_at: string;
}

export interface CreateScheduledTaskPayload {
  name: string;
  thread_id?: string;
  schedule_type: ScheduledTaskScheduleType;
  cron_expression?: string;
  run_at?: string;
  interval_seconds?: number;
  interval_value?: number;
  interval_unit?: 'seconds' | 'minutes' | 'hours';
  timezone?: string;
  prompt: string;
  stop_condition?: string;
  max_runs?: number;
  end_at?: string;
  notification_config?: Record<string, unknown>;
}

export interface UpdateScheduledTaskPayload {
  name?: string;
  thread_id?: string | null;
  schedule_type?: ScheduledTaskScheduleType;
  cron_expression?: string;
  run_at?: string | null;
  interval_seconds?: number | null;
  interval_value?: number;
  interval_unit?: 'seconds' | 'minutes' | 'hours';
  timezone?: string;
  prompt?: string;
  stop_condition?: string | null;
  max_runs?: number | null;
  end_at?: string | null;
  notification_config?: Record<string, unknown>;
  status?: 'active' | 'paused';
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

export interface ChannelCredentialField {
  name: string;
  label: string;
  type?: 'text' | 'password' | string;
  required?: boolean;
  placeholder?: string;
}

export interface ChannelProviderInfo {
  provider: string;
  display_name?: string;
  description?: string;
  auth_mode?: string;
  enabled?: boolean;
  configured?: boolean;
  running?: boolean;
  connected?: boolean;
  connectable?: boolean;
  unavailable_reason?: string | null;
  connection_status?: string;
  credential_fields?: ChannelCredentialField[];
  credential_values?: Record<string, string>;
  proactive_notifications?: boolean;
  proactive_group_notifications?: boolean;
  [key: string]: unknown;
}

export type ChannelProviderItem = ChannelProviderInfo;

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

export interface ThreadGoalState {
  active: boolean;
  objective: string;
  set_at?: string;
  updated_at?: string;
}

export interface ThreadGoalResponse {
  thread_id: string;
  active: boolean;
  objective: string | null;
  set_at?: string;
  updated_at?: string;
  goal: ThreadGoalState | null;
}

export interface ThreadCompactResult {
  thread_id: string;
  compacted: boolean;
  status: string;
  state_trimmed: boolean;
  original_messages: number;
  retained_messages: number;
  removed_messages: number;
  summary: string;
  compacted_at: string;
  compact_count: number;
  message: string;
}

export interface RemoteThreadItem {
  thread_id: string;
  title: string;
  employee_id: string;
  project_id?: string | null;
  last_message_preview?: string;
  source?: string;
  channel_type?: string;
  pinned?: boolean;
  pinned_at?: string | null;
  archived?: boolean;
  archived_at?: string | null;
  goal?: ThreadGoalState | null;
  compacted_at?: string | null;
  compact_count?: number;
  created_at: string;
  updated_at: string;
}

export interface ThreadHistoryMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
}

export interface ThreadMessagesResponse {
  thread_id: string;
  messages: ThreadHistoryMessage[];
  count: number;
}

export interface UpsertThreadPayload {
  title?: string;
  employee_id?: string;
  project_id?: string | null;
  last_message_preview?: string;
  pinned?: boolean;
  archived?: boolean;
}

export interface LocalThreadItem {
  threadId: string;
  title: string;
  employeeId: string;
  projectId?: string;
  lastMessagePreview?: string;
  source?: string;
  channelType?: string;
  pinned?: boolean;
  pinnedAt?: string;
  archived?: boolean;
  archivedAt?: string;
  goal?: ThreadGoalState | null;
  compactedAt?: string;
  compactCount?: number;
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

export interface MessageTokenUsage {
  input_tokens: number;
  output_tokens: number;
  cached_tokens?: number;
  total_tokens: number;
  estimated?: boolean;
}

export interface ChatTimelineMessage {
  id: string;
  role: 'user' | 'assistant' | 'system';
  content: string;
  reasoning?: string;
  toolCalls?: ChatToolCall[];
  runId?: string;
  ts: string;
  durationMs?: number;
  modelName?: string;
  tokenUsage?: MessageTokenUsage;
  pendingApprovals?: ToolApproval[];
  feedbackRating?: number;
  feedbackComment?: string;
}

export interface UsageTotals {
  runs: number;
  input_tokens: number;
  output_tokens: number;
  cached_tokens: number;
  total_tokens: number;
  estimated_runs?: number;
}

export interface DailyUsageItem {
  date: string;
  runs: number;
  input_tokens: number;
  output_tokens: number;
  cached_tokens: number;
  total_tokens: number;
}

export interface ModelUsageItem {
  model_name: string;
  runs: number;
  input_tokens: number;
  output_tokens: number;
  cached_tokens: number;
  total_tokens: number;
}

export interface UsageSummaryResponse {
  period_days: number;
  totals: UsageTotals;
  daily: DailyUsageItem[];
  models: ModelUsageItem[];
}

export interface ConsoleRunItem {
  run_id: string;
  thread_id: string;
  thread_title?: string;
  employee_id?: string;
  status: 'completed' | 'failed' | 'running' | 'interrupted' | string;
  raw_status?: string;
  model_name: string;
  input_tokens: number;
  output_tokens: number;
  cached_tokens: number;
  total_tokens: number;
  estimated?: boolean;
  duration_ms?: number | null;
  started_at?: string | null;
  finished_at?: string | null;
  created_at?: string | null;
  error_message?: string | null;
}

export interface ConsoleRunsResponse {
  items: ConsoleRunItem[];
  total: number;
  page: number;
  size: number;
  has_more?: boolean;
}

export interface ThreadRunUsageItem {
  run_id: string;
  status: string;
  model_name: string;
  input_tokens: number;
  output_tokens: number;
  cached_tokens: number;
  total_tokens: number;
  last_context_tokens?: number;
  estimated?: boolean;
  duration_ms?: number | null;
  started_at?: string | null;
  finished_at?: string | null;
  error_message?: string | null;
}

export interface ThreadUsageResponse {
  thread_id: string;
  model_name: string;
  context_window: number;
  context_tokens: number;
  context_percentage: number;
  context_estimated: boolean;
  runs_count: number;
  totals: {
    input_tokens: number;
    output_tokens: number;
    cached_tokens: number;
    total_tokens: number;
    estimated?: boolean;
  };
  latest_run: ThreadRunUsageItem | null;
  runs: ThreadRunUsageItem[];
}

export interface WorkspaceChangeSummary {
  total_files: number;
  added: number;
  modified: number;
  uploaded?: number;
  additions: number;
  deletions: number;
  ignored_sensitive: number;
  ignored_large: number;
}

export interface WorkspaceChangeItem {
  path: string;
  filename: string;
  category: 'output' | 'upload' | string;
  status: 'added' | 'modified' | 'uploaded' | 'unchanged' | string;
  size: number;
  mime_type?: string;
  sha256?: string;
  updated_at?: string;
  binary: boolean;
  truncated: boolean;
  skipped_reason?: string;
  additions: number;
  deletions: number;
  summary: string;
  diff: string;
}

export interface ThreadWorkspaceChangesResponse {
  thread_id: string;
  summary: WorkspaceChangeSummary;
  changes: WorkspaceChangeItem[];
}

// ---------- Wave B5: 对话级知识库 Scope、Sidecar 与 Subagent 批处理 ----------

export type KnowledgeScopeMode = 'all' | 'disabled' | 'selected';

export interface KnowledgeScopeSelection {
  mode: KnowledgeScopeMode;
  datasetIds: string[];
  projectIds: string[];
}

export interface KnowledgeCatalogDocument {
  id: string;
  project_id?: string | null;
  name: string;
  size_bytes: number;
  mime_type?: string;
  summary?: string | null;
  updated_at?: string | null;
}

export interface KnowledgeCatalogProject {
  id: string;
  name: string;
  description: string;
  document_count: number;
  documents: KnowledgeCatalogDocument[];
  updated_at?: string | null;
}

export interface KnowledgeCatalogDataset {
  id: string;
  name: string;
  description?: string;
  provider: string;
  provider_type?: string;
  document_count?: number | null;
  updated_at?: string | null;
}

export interface KnowledgeCatalogProvider {
  name: string;
  type: string;
  enabled: boolean;
  available: boolean;
  capabilities: string[];
  error?: string | null;
  datasets: KnowledgeCatalogDataset[];
}

export interface KnowledgeCatalogResponse {
  projects: KnowledgeCatalogProject[];
  providers: KnowledgeCatalogProvider[];
  datasets: KnowledgeCatalogDataset[];
  total_projects: number;
  total_documents: number;
  total_datasets: number;
  enabled_external_providers: string[];
}

export type SubagentBatchStatus =
  | 'pending'
  | 'running'
  | 'paused'
  | 'completed'
  | 'partial_failed'
  | 'failed'
  | 'cancelled'
  | string;

export interface SubagentBatchItem {
  id: string;
  batch_id: string;
  item_key: string;
  role_name: string;
  model_name?: string | null;
  prompt: string;
  depends_on: string[];
  status: 'pending' | 'running' | 'completed' | 'failed' | 'cancelled' | string;
  result_summary: string;
  error_message?: string | null;
  started_at?: string | null;
  finished_at?: string | null;
  created_at: string;
  updated_at: string;
}

export interface SubagentBatchSummary {
  id: string;
  thread_id: string;
  run_id: string;
  title: string;
  status: SubagentBatchStatus;
  summary_text: string;
  max_concurrency: number;
  total_items: number;
  completed_items: number;
  failed_items: number;
  running_items: number;
  pending_items: number;
  cancelled_items: number;
  created_at: string;
  updated_at: string;
}

export interface SubagentBatchDetail extends SubagentBatchSummary {
  items: SubagentBatchItem[];
}

export interface CreateSubagentBatchItemPayload {
  item_key?: string;
  role_name?: string;
  model_name?: string;
  prompt: string;
  depends_on?: string[];
}

export interface CreateSubagentBatchPayload {
  title?: string;
  max_concurrency?: number;
  items: CreateSubagentBatchItemPayload[];
}

export interface SidecarQuoteContext {
  id: string;
  text: string;
  sourceMessageId?: string;
}

export type QueuedMessageMode = 'queue' | 'steer';

export interface QueuedResearchMessage {
  id: string;
  promptToSend: string;
  displayText: string;
  mode: QueuedMessageMode;
  createdAt: string;
}

export interface DwsStatusResponse {
  user_id: string;
  dws_installed: boolean;
  isolation_enabled: boolean;
  profile_initialized: boolean;
  credentials_present: boolean;
  authenticated: boolean;
  token_valid: boolean;
  profile: string;
  account_name: string;
  org_name: string;
  auth_message: string;
  listener_running: boolean;
  listener_state: 'stopped' | 'starting' | 'listening' | 'error' | string;
  active_kinds: string[];
  listener_error: string;
  pending_drafts?: number;
  hitl_write_guard_enabled: boolean;
  login_instruction: string;
}

export interface DwsDeviceLoginSnapshot {
  session_id: string;
  status: 'starting' | 'awaiting_user' | 'completed' | 'failed' | 'cancelled' | 'expired' | string;
  verification_url: string;
  user_code: string;
  message: string;
  expires_at: string;
}

export type DwsAutoReplyMode = 'draft' | 'auto' | 'forward' | 'ok_forward';
export type DwsAutoReplyScope = 'direct' | 'at_me' | 'both' | 'group';

export interface DwsAutoReplySettings {
  user_id: string;
  enabled: boolean;
  mode: DwsAutoReplyMode;
  scope: DwsAutoReplyScope;
  employee_id: string | null;
  custom_instructions: string;
  excluded_senders: string[];
  max_replies_per_hour: number;
  conversation_cooldown_seconds: number;
  watch_chat_ids?: string;
  forward_to_user?: string;
  version: number;
  updated_at: string;
  listener_running: boolean;
  listener_state: string;
  active_kinds: string[];
  listener_error: string;
}

export interface UpdateDwsAutoReplySettingsPayload {
  enabled?: boolean;
  mode?: DwsAutoReplyMode;
  scope?: DwsAutoReplyScope;
  employee_id?: string | null;
  custom_instructions?: string;
  excluded_senders?: string[];
  max_replies_per_hour?: number;
  conversation_cooldown_seconds?: number;
  watch_chat_ids?: string;
  forward_to_user?: string;
}

export interface DwsAutoReplyLogItem {
  id: string;
  event_key: string;
  listen_kind: string;
  conversation_id: string;
  sender_open_id: string;
  sender_name: string;
  incoming_text: string;
  reply_text: string;
  status: 'draft' | 'sending' | 'sent' | 'skipped' | 'failed' | 'discarded' | string;
  detail: string;
  created_at: string;
  updated_at: string;
}

export interface DwsRuntimeState {
  running: boolean;
  state: 'stopped' | 'starting' | 'listening' | 'error' | string;
  active_kinds: string[];
  last_error: string;
}

export interface DwsAutoReplyLogsResponse {
  logs: DwsAutoReplyLogItem[];
  total: number;
  pending_drafts?: number;
}

export type PersonalImPlatform = 'dingtalk' | 'feishu';

export type LarkAutoReplyMode = 'draft_approval' | 'whitelist_auto' | 'full_auto';

export interface LarkRuntimeState {
  running: boolean;
  state: 'stopped' | 'starting' | 'running' | 'listening' | 'polling' | 'error' | string;
  watched_chats: string[];
  poll_interval_seconds: number;
  last_poll_at?: string | null;
  last_error: string;
}

export interface LarkStatusInfo {
  user_id: string;
  lark_installed: boolean;
  feishu_app_configured: boolean;
  profile_app_configured?: boolean;
  profile_app_id?: string;
  isolation_enabled: boolean;
  profile_initialized: boolean;
  credentials_present: boolean;
  authenticated: boolean;
  token_valid: boolean;
  account_name: string;
  org_name: string;
  user_open_id: string;
  auth_message: string;
  runtime: LarkRuntimeState;
  listener_running: boolean;
  listener_state: string;
  listener_error: string;
  pending_drafts: number;
  login_instruction: string;
}

export interface LarkProfileInitResult {
  user_id: string;
  profile_initialized: boolean;
  credentials_present: boolean;
  feishu_app_configured: boolean;
  status: string;
}

export interface LarkProfileClearResult {
  user_id: string;
  cleared: boolean;
  status: string;
}

export interface LarkAuthSessionInfo {
  login_id: string;
  session_id: string;
  kind?: 'auth_login' | 'config_init_new' | string;
  status: 'starting' | 'awaiting_user' | 'completed' | 'failed' | 'cancelled' | 'expired' | string;
  verification_url: string;
  user_code: string;
  message: string;
  expires_at: string;
}

export interface LarkAssistantSettings {
  user_id: string;
  enabled: boolean;
  mode: LarkAutoReplyMode;
  employee_id: string | null;
  watch_chat_ids: string;
  poll_interval_seconds: number;
  allowed_chat_ids: string;
  allowed_sender_ids: string;
  excluded_senders: string[];
  custom_prompt: string;
  reply_suffix: string;
  max_daily_replies: number;
  conversation_cooldown_seconds: number;
  version: number;
  updated_at: string;
  runtime: LarkRuntimeState;
  listener_running: boolean;
  listener_state: string;
  listener_error: string;
}

export interface UpdateLarkAssistantSettingsPayload {
  enabled?: boolean;
  mode?: LarkAutoReplyMode;
  employee_id?: string | null;
  watch_chat_ids?: string;
  poll_interval_seconds?: number;
  allowed_chat_ids?: string;
  allowed_sender_ids?: string;
  excluded_senders?: string[];
  custom_prompt?: string;
  reply_suffix?: string;
  max_daily_replies?: number;
  conversation_cooldown_seconds?: number;
}

export interface LarkAutoReplyLogItem {
  id: string;
  event_key: string;
  chat_id: string;
  message_id: string;
  sender_open_id: string;
  sender_name: string;
  incoming_text: string;
  reply_text: string;
  status: 'draft' | 'sending' | 'sent' | 'skipped' | 'failed' | 'discarded' | string;
  detail: string;
  created_at: string;
  updated_at: string;
}

export interface LarkAutoReplyLogsResponse {
  logs: LarkAutoReplyLogItem[];
  total: number;
  pending_drafts: number;
}

export interface LarkChatSummary {
  chat_id: string;
  name: string;
  chat_mode: string;
  description: string;
}

export interface LarkChatListResponse {
  chats: LarkChatSummary[];
  total: number;
  notice: string;
}
