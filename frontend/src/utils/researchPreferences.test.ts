import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ModelInfo } from '../types/waker';
import {
  MODEL_FAVORITES_STORAGE_KEY,
  buildAguiForwardedProps,
  defaultReasoningEffortForMode,
  filterModels,
  getResolvedMode,
  groupModelsForPicker,
  isModeAvailableForModel,
  isThinkingEnabledForMode,
  loadLocalResearchPrefs,
  loadStoredModelList,
  parseAgentMode,
  parseApprovalMode,
  parseReasoningEffort,
  recordRecentModel,
  saveLocalResearchPrefs,
  saveStoredModelList,
  toggleFavoriteModel,
} from './researchPreferences';

const SAMPLE_MODELS: ModelInfo[] = [
  {
    name: 'gemini-3.5-flash-lite',
    display_name: 'Gemini 3.5 Flash Lite',
    provider: 'litellm',
    supports_thinking: true,
    supports_vision: true,
    context_window: 1048576,
    is_default: true,
  },
  {
    name: 'gemini-4-hydrogen',
    display_name: 'Gemini 4 Hydrogen',
    provider: 'litellm',
    supports_thinking: true,
    supports_vision: true,
    context_window: 1048576,
    is_default: false,
  },
  {
    name: 'fast-non-thinking',
    display_name: 'Fast Non Thinking',
    provider: 'openai',
    supports_thinking: false,
    supports_vision: false,
    context_window: 128000,
    is_default: false,
  },
];

describe('researchPreferences 4-tier session mode, model picker & preferences helpers', () => {
  beforeEach(() => {
    const store = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => {
        store.set(k, v);
      },
      removeItem: (k: string) => {
        store.delete(k);
      },
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('parses 4-tier agent mode strictly and rejects workspace mode values', () => {
    expect(parseAgentMode('flash')).toBe('flash');
    expect(parseAgentMode('THINKING')).toBe('thinking');
    expect(parseAgentMode(' pro ')).toBe('pro');
    expect(parseAgentMode('Ultra')).toBe('ultra');

    // Workspace view values must NOT be treated as agent session tier
    expect(parseAgentMode('console')).toBeNull();
    expect(parseAgentMode('research')).toBeNull();
    expect(parseAgentMode(null)).toBeNull();

    expect(parseReasoningEffort('minimal')).toBe('minimal');
    expect(parseReasoningEffort('HIGH')).toBe('high');
    expect(parseReasoningEffort('extreme')).toBeNull();

    expect(parseApprovalMode('ask')).toBe('ask');
    expect(parseApprovalMode('auto')).toBe('auto');
    expect(parseApprovalMode('full')).toBe('full');
    expect(parseApprovalMode('unsafe')).toBeNull();
  });

  it('maps 4-tier modes to effort presets and respects supports_thinking constraint', () => {
    expect(defaultReasoningEffortForMode('flash')).toBe('minimal');
    expect(defaultReasoningEffortForMode('thinking')).toBe('low');
    expect(defaultReasoningEffortForMode('pro')).toBe('medium');
    expect(defaultReasoningEffortForMode('ultra')).toBe('high');

    const thinkingModel = SAMPLE_MODELS[0]!;
    const plainModel = SAMPLE_MODELS[2]!;

    expect(getResolvedMode('ultra', thinkingModel)).toBe('ultra');
    expect(getResolvedMode(undefined, thinkingModel)).toBe('pro');
    expect(isModeAvailableForModel('pro', thinkingModel)).toBe(true);
    expect(isThinkingEnabledForMode('flash', thinkingModel)).toBe(false);
    expect(isThinkingEnabledForMode('thinking', thinkingModel)).toBe(true);
    expect(isThinkingEnabledForMode('pro', thinkingModel)).toBe(true);
    expect(isThinkingEnabledForMode('ultra', thinkingModel)).toBe(true);

    // Model without supports_thinking clamps mode to flash and disables thinking
    expect(getResolvedMode('ultra', plainModel)).toBe('flash');
    expect(getResolvedMode('pro', plainModel)).toBe('flash');
    expect(isModeAvailableForModel('flash', plainModel)).toBe(true);
    expect(isModeAvailableForModel('thinking', plainModel)).toBe(false);
    expect(isModeAvailableForModel('pro', plainModel)).toBe(false);
    expect(isModeAvailableForModel('ultra', plainModel)).toBe(false);
    expect(isThinkingEnabledForMode('ultra', plainModel)).toBe(false);
  });

  it('filters and groups models by search query, provider, favorites, and recent usage', () => {
    expect(filterModels(SAMPLE_MODELS, 'hydrogen', '')).toHaveLength(1);
    expect(filterModels(SAMPLE_MODELS, '', 'openai').map((m) => m.name)).toEqual([
      'fast-non-thinking',
    ]);
    expect(filterModels(SAMPLE_MODELS, 'flash', 'litellm').map((m) => m.name)).toEqual([
      'gemini-3.5-flash-lite',
    ]);

    const grouped = groupModelsForPicker(
      SAMPLE_MODELS,
      ['gemini-4-hydrogen'],
      ['gemini-4-hydrogen', 'fast-non-thinking'],
    );
    expect(grouped.favorites.map((m) => m.name)).toEqual(['gemini-4-hydrogen']);
    // Favorites are deduplicated out of recent & others
    expect(grouped.recent.map((m) => m.name)).toEqual(['fast-non-thinking']);
    expect(grouped.others.map((m) => m.name)).toEqual(['gemini-3.5-flash-lite']);

    const recent = recordRecentModel(['m1', 'm2', 'm3'], 'm2', 3);
    expect(recent).toEqual(['m2', 'm1', 'm3']);

    const addedFav = toggleFavoriteModel([], 'gemini-4-hydrogen');
    expect(addedFav).toEqual(['gemini-4-hydrogen']);
    expect(toggleFavoriteModel(addedFav, 'gemini-4-hydrogen')).toEqual([]);
  });

  it('persists local research preferences and builds AG-UI forwardedProps payload cleanly', () => {
    saveLocalResearchPrefs({
      mode: 'ultra',
      reasoningEffort: 'high',
      modelName: 'gemini-4-hydrogen',
      approvalMode: 'ask',
    });
    expect(loadLocalResearchPrefs()).toEqual({
      mode: 'ultra',
      reasoningEffort: 'high',
      modelName: 'gemini-4-hydrogen',
      approvalMode: 'ask',
    });

    saveStoredModelList(MODEL_FAVORITES_STORAGE_KEY, ['gemini-4-hydrogen', 'gemini-3.5-flash-lite']);
    expect(loadStoredModelList(MODEL_FAVORITES_STORAGE_KEY)).toEqual([
      'gemini-4-hydrogen',
      'gemini-3.5-flash-lite',
    ]);

    const props = buildAguiForwardedProps({
      projectId: 'proj-42',
      mode: 'ultra',
      modelName: 'gemini-4-hydrogen',
      reasoningEffort: 'high',
      approvalMode: 'ask',
      thinkingEnabled: true,
    });
    expect(props).toEqual({
      projectId: 'proj-42',
      mode: 'ultra',
      modelName: 'gemini-4-hydrogen',
      reasoningEffort: 'high',
      approvalMode: 'ask',
      thinkingEnabled: true,
    });
  });
});
