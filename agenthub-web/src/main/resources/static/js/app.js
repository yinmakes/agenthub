/* 应用入口：路由、壳状态与全局上下文。 */
import { api } from './api.js';
import { h, icon, closeOverlay, loading, alert, drawer, field, input, tag, toast } from './ui.js';
import { RunsList, RunDetail, openRunDrawer } from './views/runs.js';
import { ChatWorkbench } from './views/chat.js';
import { SkillsList, SkillDetail } from './views/skills.js';
import { AgentsList, AgentDetail } from './views/agents.js';
import { Capabilities } from './views/capabilities.js';
import { EvalsList, EvalRunDetail } from './views/evals.js';
import { renderLogin, AdminView, openChangePasswordDrawer } from './views/auth.js';
import { ApiKeysView } from './views/apiKeys.js';

const ROUTES = [
  { pattern: /^\/chat$/, nav: '/chat', title: '对话', subtitle: '与智能体进行多轮交互式问答，支持实时流式输出与图表展示', view: ChatWorkbench },
  { pattern: /^\/chat\/([^/]+)$/, nav: '/chat', title: '对话', subtitle: '与智能体进行多轮交互式问答，支持实时流式输出与图表展示', view: ChatWorkbench },
  { pattern: /^\/runs$/, nav: '/runs', title: '运行记录', subtitle: '发起任务，查看智能体的执行轨迹与输出', view: RunsList },
  { pattern: /^\/runs\/([^/]+)$/, nav: '/runs', title: '运行详情', view: RunDetail },
  { pattern: /^\/evals$/, nav: '/evals', title: '评测', subtitle: '用确定性断言集回归验证技能版本、草稿与模型切换', view: EvalsList },
  { pattern: /^\/eval-runs\/([^/]+)$/, nav: '/evals', title: '评测报告', view: EvalRunDetail },
  { pattern: /^\/skills$/, nav: '/skills', title: '技能', subtitle: '技能包定义智能体如何使用能力，发布版本后可绑定到智能体', view: SkillsList },
  { pattern: /^\/skills\/([^/]+)$/, nav: '/skills', title: '技能详情', view: SkillDetail },
  { pattern: /^\/agents$/, nav: '/agents', title: '智能体', subtitle: '把技能版本与能力组合成一个可运行的助手', view: AgentsList },
  { pattern: /^\/agents\/([^/]+)$/, nav: '/agents', title: '智能体详情', view: AgentDetail },
  { pattern: /^\/capabilities$/, nav: '/capabilities', title: '能力接入', subtitle: '能力是智能体可调用的连接：HTTP 接口、数据库、MCP 服务', view: Capabilities },
  { pattern: /^\/api-keys$/, nav: '/api-keys', title: 'API 接入', subtitle: '管理开放 API Key，供外部系统或 OpenAI SDK 调用已构建的智能体', view: ApiKeysView },
  { pattern: /^\/admin$/, nav: '/admin', title: '系统管理', subtitle: '管理团队成员、角色权限与操作审计日志', view: AdminView },
];
const LEGACY = { run: '/runs', skills: '/skills', agents: '/agents', capabilities: '/capabilities' };
const NAV_ICON = { '/chat': 'chat', '/runs': 'runs', '/evals': 'evals', '/skills': 'skills', '/agents': 'agents', '/capabilities': 'plug', '/api-keys': 'key', '/admin': 'shield' };

const shell = document.querySelector('.shell');
const authRoot = document.getElementById('auth-root');
let authState = { enabled: false, authenticated: true, user: null };

const content = document.getElementById('content');
const actions = document.getElementById('page-actions');
const store = { data: null, async load() { this.data = await api('/studio'); paintSystem(this.data); return this.data; } };

const ctx = {
  store,
  get data() { return store.data; },
  auth: () => authState,
  authEnabled: () => Boolean(authState.enabled),
  user: () => authState.user,
  can(perm) {
    if (!authState.enabled) return true;
    const role = authState.user?.role;
    if (role === 'ADMIN') return true;
    if (perm === 'build') return role === 'BUILDER';
    return false;
  },
  canManage(resource) {
    if (!authState.enabled) return true;
    const user = authState.user;
    if (!user) return false;
    if (user.role === 'ADMIN') return true;
    return user.role === 'BUILDER' && Boolean(resource?.ownerId) && resource.ownerId === user.id;
  },
  ownerLabel(ownerId) {
    if (!ownerId) return '系统共享';
    if (authState.user?.id === ownerId) return '我';
    const found = (store.data?.users ?? []).find(u => u.id === ownerId);
    return found ? (found.displayName || found.username) : '团队成员';
  },
  load: () => store.load(),
  navigate(path) { if (currentPath() === path) render(); else location.hash = '#' + path; },
  rerender: () => render(),
  setTitle(title, subtitle = '') {
    document.getElementById('page-title').textContent = title;
    document.getElementById('page-subtitle').textContent = subtitle;
    document.title = title === 'AgentHub' ? title : `${title} · AgentHub`;
  },
  setActions(...nodes) { actions.append(...nodes); },
  openRunDrawer: prefill => openRunDrawer(ctx, prefill),
};

function currentPath() {
  let path = location.hash.replace(/^#/, '').replace(/^\//, '');
  if (!path) return '/chat';
  if (LEGACY[path]) return LEGACY[path];
  return '/' + path;
}

let cleanup = null;
let token = 0;

async function render() {
  const current = ++token;
  cleanup?.(); cleanup = null;
  closeOverlay();
  if (authState.enabled && !authState.authenticated) {
    showLogin();
    return;
  }
  shell.hidden = false;
  authRoot.hidden = true;
  const path = currentPath();
  if (path === '/login') { location.hash = '#/chat'; return; }
  const route = ROUTES.map(item => [item, item.pattern.exec(path)]).find(([, match]) => match);
  if (!route) { location.hash = '#/chat'; return; }
  const [definition, match] = route;
  ctx.setTitle(definition.title, definition.subtitle ?? '');
  actions.replaceChildren();
  for (const link of document.querySelectorAll('.nav a')) {
    if (link.dataset.route === definition.nav) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  content.replaceChildren(loading());
  try {
    if (!store.data) await store.load();
    if (current !== token) return;
    content.replaceChildren();
    cleanup = await definition.view(content, ctx, match.slice(1).map(decodeURIComponent)) ?? null;
  } catch (failure) {
    if (current !== token) return;
    content.replaceChildren(h('div', { class: 'card' }, h('div', { class: 'card-body' },
      alert('err', '加载失败：', failure.message),
      h('div', { style: { marginTop: '14px' } }, h('button', { class: 'btn secondary', onclick: () => render() }, icon('refresh'), '重试')))));
  }
}

/* 模型管理：维护可持久化的模型配置列表，支持一键切换与重启自动恢复。 */
const DEPLOYED_PROFILE_ID = '__deployed__';
const DEMO_PROFILE_ID = '__demo__';
const MODEL_PROTOCOLS = [
  { mode: 'OPENAI', title: 'OpenAI 兼容', sub: 'vLLM / Ollama / 私有网关', glyph: 'globe' },
  { mode: 'DASHSCOPE', title: 'DashScope', sub: '阿里云通义千问', glyph: 'sparkles' },
];

async function openModelSettings(ctx) {
  let status = await api('/model-settings');
  const root = h('div', { class: 'model-drawer' });
  let deleteTimers = [];

  function clearDeleteTimers() {
    deleteTimers.forEach(id => clearTimeout(id));
    deleteTimers = [];
  }

  async function refreshStatus() {
    status = await api('/model-settings');
    await ctx.load();
    renderList();
  }

  async function activate(id, label, button) {
    if (button) button.disabled = true;
    try {
      status = await api(`/model-settings/profiles/${encodeURIComponent(id)}/activate`, { method: 'POST' });
      await ctx.load();
      renderList();
      toast(`已切换到「${label}」，后续运行立即生效`);
    } catch (failure) {
      toast(failure.message, 'error');
      if (button) button.disabled = false;
    }
  }

  function protocolBadge(mode) {
    if (mode === 'OPENAI') return h('span', { class: 'kind', 'data-kind': 'HTTP' }, 'OpenAI 兼容');
    if (mode === 'DASHSCOPE') return h('span', { class: 'kind', 'data-kind': 'MCP' }, 'DashScope');
    return tag('离线演示', 'warn');
  }

  function makeDeleteButton(profile) {
    let armed = false;
    let timer = null;
    const btn = h('button', { class: 'btn sm ghost model-del-btn', type: 'button' }, '删除');
    const resetBtn = () => {
      armed = false;
      btn.className = 'btn sm ghost model-del-btn';
      btn.textContent = '删除';
      if (timer) { clearTimeout(timer); timer = null; }
    };
    btn.addEventListener('click', async () => {
      if (!armed) {
        armed = true;
        btn.className = 'btn sm danger model-del-btn';
        btn.textContent = '确认删除？';
        timer = setTimeout(resetBtn, 3500);
        deleteTimers.push(timer);
        return;
      }
      if (timer) { clearTimeout(timer); timer = null; }
      btn.disabled = true;
      try {
        await api(`/model-settings/profiles/${encodeURIComponent(profile.id)}`, { method: 'DELETE' });
        await refreshStatus();
        toast(`已删除模型配置「${profile.name}」`);
      } catch (failure) {
        toast(failure.message, 'error');
        btn.disabled = false;
        resetBtn();
      }
    });
    return btn;
  }

  function builtinCard({ id, title, desc, mode }) {
    const active = status.activeProfileId === id;
    const useBtn = active ? null : h('button', { class: 'btn sm secondary', type: 'button' }, '使用');
    if (useBtn) useBtn.addEventListener('click', () => activate(id, title, useBtn));
    return h('div', { class: 'model-card', 'data-active': active ? 'true' : 'false' },
      h('div', { class: 'model-card-top' },
        h('div', { class: 'model-card-title' },
          h('strong', {}, title),
          protocolBadge(mode),
          active ? tag('当前使用', 'accent') : null),
        h('div', { class: 'model-card-actions' }, useBtn)),
      h('div', { class: 'model-card-meta' }, desc));
  }

  function savedCard(profile) {
    const active = status.activeProfileId === profile.id;
    const useBtn = active ? null : h('button', { class: 'btn sm primary', type: 'button' }, '使用');
    if (useBtn) useBtn.addEventListener('click', () => activate(profile.id, profile.name, useBtn));
    const metaParts = [profile.modelName];
    if (profile.baseUrl) metaParts.push(profile.baseUrl);
    if (profile.hasSecret) {
      metaParts.push('API Key：' + (profile.secretHint || '已加密保存'));
    } else if (profile.credentialRef) {
      metaParts.push('环境变量：' + profile.credentialRef);
    } else {
      metaParts.push('凭据：部署默认 Key');
    }
    return h('div', { class: 'model-card', 'data-active': active ? 'true' : 'false' },
      h('div', { class: 'model-card-top' },
        h('div', { class: 'model-card-title' },
          h('strong', {}, profile.name),
          protocolBadge(profile.mode),
          active ? tag('当前使用', 'accent') : null),
        h('div', { class: 'model-card-actions' },
          useBtn,
          h('button', { class: 'btn sm secondary', type: 'button', onclick: () => renderEditor(profile) }, '编辑'),
          makeDeleteButton(profile))),
      h('div', { class: 'model-card-meta mono' }, metaParts.join(' · ')));
  }

  function renderList() {
    clearDeleteTimers();
    const deployedDesc = status.deployed.mode === 'DEMO'
      ? '启动环境未配置模型，默认使用离线演示引擎'
      : `${status.deployed.modelName}${status.deployed.baseUrl ? ' · ' + status.deployed.baseUrl : ' · DashScope'}`;
    const legacyBanner = status.overridden && !status.activeProfileId
      ? alert('info', '当前处于临时运行时切换（未关联已保存配置），点击下方任意卡片即可切换并持久化。')
      : null;

    const savedSection = status.profiles.length
      ? h('div', { class: 'model-list' }, status.profiles.map(savedCard))
      : h('div', { class: 'model-empty' },
        h('p', {}, '还没有保存任何模型配置'),
        h('small', {}, '点击右上角「新增模型」，保存常用模型后可一键切换。'));

    root.replaceChildren(...[
      h('div', { class: 'model-bar' },
        h('span', { class: 'field-hint' }, '支持直接输入 API Key（服务端加密保存，永不回显）或引用环境变量；切换选择会在重启后自动恢复。'),
        h('button', { class: 'btn sm primary', type: 'button', onclick: () => renderEditor(null) }, icon('plus', 14), '新增模型')),
      legacyBanner,
      h('div', { class: 'model-group' },
        h('h3', { class: 'section-title' }, '内置选项'),
        h('div', { class: 'model-list' },
          builtinCard({ id: DEPLOYED_PROFILE_ID, title: '部署默认', desc: deployedDesc, mode: status.deployed.mode }),
          status.deployed.mode !== 'DEMO'
            ? builtinCard({ id: DEMO_PROFILE_ID, title: '离线演示', desc: '内置离线演示引擎，无需外部 API Key，适合快速验证流程', mode: 'DEMO' })
            : null)),
      h('div', { class: 'model-group' },
        h('h3', { class: 'section-title' }, `已保存模型 (${status.profiles.length})`),
        savedSection),
    ].filter(Boolean));
  }

  function renderEditor(profile) {
    clearDeleteTimers();
    const editing = Boolean(profile);
    const editingActive = editing && status.activeProfileId === profile.id;
    let selectedMode = profile?.mode ?? 'OPENAI';
    let authMode = editing ? (profile.hasSecret ? 'direct' : 'env') : 'direct';

    const errorBox = h('div', { class: 'form-error', role: 'alert', hidden: true });
    const nameInput = input('profileName', {
      value: profile?.name ?? '',
      required: false,
      maxlength: 80,
      placeholder: '如 内网 Qwen-27B / 生产 DeepSeek',
    });
    const modelInput = input('profileModelName', {
      value: profile?.modelName ?? '',
      required: false,
      maxlength: 120,
      placeholder: '如 qwen-27b / qwen-max',
    });
    const baseUrlInput = input('profileBaseUrl', {
      value: profile?.baseUrl ?? '',
      required: false,
      maxlength: 300,
      placeholder: '如 https://api.example.com',
    });
    const pathInput = input('profileCompletionsPath', {
      value: profile?.completionsPath ?? '',
      required: false,
      maxlength: 300,
      placeholder: status.deployed.completionsPath || '/v1/chat/completions',
    });
    const apiKeyInput = h('input', {
      class: 'input',
      name: 'profileApiKey',
      type: 'password',
      autocomplete: 'new-password',
      maxlength: 2048,
      placeholder: editing && profile.hasSecret
        ? `已加密保存（${profile.secretHint || '****'}），留空则保持不变`
        : '粘贴 API Key（如 sk-... 或 UUID）',
    });
    const keyRefInput = input('profileKeyRef', {
      value: profile?.credentialRef ?? '',
      required: false,
      maxlength: 64,
      placeholder: '环境变量名，如 MY_OPENAI_API_KEY',
    });
    const keyHint = h('div', { class: 'field-hint' });
    const openAiFields = h('div', { class: 'form-stack' },
      field('Base URL', baseUrlInput, { hint: '须以 http:// 或 https:// 开头。' }),
      field('接口路径', pathInput, { optional: '留空沿用部署配置' }));

    const directPanel = field('API Key', apiKeyInput, {
      hint: '服务端 AES-GCM 加密保存，接口、日志与页面永不回显明文。',
    });
    const envPanel = field('API Key 引用名', keyRefInput, { hint: keyHint });

    const authTabDirect = h('button', {
      type: 'button',
      'aria-selected': authMode === 'direct' ? 'true' : 'false',
      onclick: () => { authMode = 'direct'; syncAuthMode(); },
    }, '直接输入 API Key');
    const authTabEnv = h('button', {
      type: 'button',
      'aria-selected': authMode === 'env' ? 'true' : 'false',
      onclick: () => { authMode = 'env'; syncAuthMode(); },
    }, '引用环境变量');

    const modeCards = MODEL_PROTOCOLS.map(item => h('button', {
      type: 'button',
      class: 'kind-card',
      'data-kind': item.mode,
      'aria-pressed': item.mode === selectedMode ? 'true' : 'false',
      onclick: () => { selectedMode = item.mode; syncMode(); },
    },
      h('span', { class: 'kind-card-icon' }, icon(item.glyph, 17)),
      h('span', { class: 'kind-card-body' },
        h('span', { class: 'kind-card-title' }, item.title),
        h('span', { class: 'kind-card-sub' }, item.sub))));

    function syncAuthMode() {
      const isDirect = authMode === 'direct';
      authTabDirect.setAttribute('aria-selected', isDirect ? 'true' : 'false');
      authTabEnv.setAttribute('aria-selected', !isDirect ? 'true' : 'false');
      directPanel.hidden = !isDirect;
      envPanel.hidden = isDirect;
    }

    function syncMode() {
      modeCards.forEach(card => {
        card.setAttribute('aria-pressed', card.dataset.kind === selectedMode ? 'true' : 'false');
      });
      const isOpenAi = selectedMode === 'OPENAI';
      openAiFields.hidden = !isOpenAi;
      const configured = isOpenAi ? status.openAiKeyConfigured : status.dashScopeKeyConfigured;
      keyRefInput.placeholder = configured ? '留空使用部署配置的 Key' : '部署未配置 Key，请填环境变量名';
      keyHint.textContent = '引用名即部署配置中的属性名或环境变量名，真实密钥不会写入数据库或页面。'
        + (configured ? ' 当前部署已配置默认 Key，可留空。' : ' 当前部署未配置默认 Key，必须填写引用名。');
    }
    syncMode();
    syncAuthMode();

    const saveButtons = [];
    async function submitProfile(activateAfter) {
      errorBox.hidden = true;
      const isDirect = authMode === 'direct';
      const payload = {
        name: nameInput.value.trim(),
        mode: selectedMode,
        modelName: modelInput.value.trim(),
        baseUrl: selectedMode === 'OPENAI' ? baseUrlInput.value.trim() : '',
        completionsPath: selectedMode === 'OPENAI' ? pathInput.value.trim() : '',
        credentialRef: isDirect ? '' : keyRefInput.value.trim(),
        apiKey: isDirect ? apiKeyInput.value.trim() : '',
        clearSecret: !isDirect,
        activate: activateAfter,
      };
      saveButtons.forEach(btn => { btn.disabled = true; });
      try {
        if (editing) {
          await api(`/model-settings/profiles/${encodeURIComponent(profile.id)}`, { method: 'PUT', body: payload });
          if (activateAfter && !editingActive) {
            await api(`/model-settings/profiles/${encodeURIComponent(profile.id)}/activate`, { method: 'POST' });
          }
          await refreshStatus();
          toast(editingActive ? `已更新并刷新当前模型「${payload.name}」` :
            (activateAfter ? `已保存并切换到「${payload.name}」` : `已保存「${payload.name}」`));
        } else {
          await api('/model-settings/profiles', { method: 'POST', body: payload });
          await refreshStatus();
          toast(activateAfter ? `已新增并切换到「${payload.name}」` : `已新增模型「${payload.name}」`);
        }
      } catch (failure) {
        errorBox.replaceChildren(icon('alert'), failure.message);
        errorBox.hidden = false;
      } finally {
        saveButtons.forEach(btn => { btn.disabled = false; });
      }
    }

    const cancelBtn = h('button', { class: 'btn secondary', type: 'button', onclick: renderList }, '取消');
    const actionsRow = h('div', { class: 'model-editor-actions' }, cancelBtn);
    if (editingActive) {
      const saveActiveBtn = h('button', { class: 'btn primary', type: 'button', onclick: () => submitProfile(false) }, '保存并立即生效');
      saveButtons.push(saveActiveBtn);
      actionsRow.append(saveActiveBtn);
    } else {
      const saveOnlyBtn = h('button', { class: 'btn secondary', type: 'button', onclick: () => submitProfile(false) }, '仅保存');
      const saveSwitchBtn = h('button', { class: 'btn primary', type: 'button', onclick: () => submitProfile(true) }, '保存并切换');
      saveButtons.push(saveOnlyBtn, saveSwitchBtn);
      actionsRow.append(saveOnlyBtn, saveSwitchBtn);
    }

    root.replaceChildren(
      h('div', { class: 'model-editor-head' },
        h('button', { class: 'btn sm ghost', type: 'button', onclick: renderList }, icon('chevronLeft', 14), '返回模型列表'),
        h('h3', { class: 'section-title' }, editing ? '编辑模型' : '新增模型')),
      errorBox,
      h('div', { class: 'form-section' },
        h('div', { class: 'field' },
          h('span', { class: 'field-label' }, '模型协议'),
          h('div', { class: 'kind-cards kind-cards-2' }, modeCards)),
        field('显示名称', nameInput, { hint: '用于在侧边栏和模型列表中区分不同配置。' }),
        field('模型名称', modelInput),
        openAiFields,
        h('div', { class: 'field' },
          h('span', { class: 'field-label' }, '凭据方式'),
          h('div', { class: 'tabs', role: 'tablist' }, authTabDirect, authTabEnv)),
        directPanel,
        envPanel),
      actionsRow);
    setTimeout(() => nameInput.focus(), 20);
  }

  renderList();
  drawer({
    title: '模型管理',
    description: '管理全局默认模型与已保存的模型列表；各智能体也可在编辑时单独指定其中某个模型。',
    content: root,
    hideFooter: true,
    onSubmit: async () => {},
  });
}

function paintSystem(data) {
  const model = document.getElementById('sys-model');
  const names = { DEMO: '离线演示模型', DASHSCOPE: data.model, OPENAI: data.model };
  const label = data.modelLabel || (names[data.mode] ?? data.model ?? data.mode);
  model.textContent = label;
  model.title = data.modelOverridden
    ? `当前使用：${label}（点击管理已保存的模型配置）`
    : (data.mode === 'DEMO' ? '部署默认：离线演示模型（点击管理或新增模型配置）' : `部署默认：${data.model}（${data.mode === 'OPENAI' ? 'OpenAI 兼容' : 'DashScope'}）`);
  document.getElementById('sys-model-dot').dataset.tone = data.mode === 'DEMO' ? 'warn' : 'ok';
}

function showLogin() {
  shell.hidden = true;
  authRoot.hidden = false;
  renderLogin(authRoot, async status => {
    authState = status;
    paintAuth(status);
    store.data = null;
    shell.hidden = false;
    authRoot.hidden = true;
    location.hash = '#/chat';
    render();
  });
}

function paintAuth(status) {
  const row = document.getElementById('sys-user-row');
  const adminLink = document.getElementById('nav-admin');
  const show = Boolean(status.enabled && status.user);
  row.hidden = !show;
  if (show) {
    document.getElementById('sys-user-role').textContent = status.user.role;
    document.getElementById('sys-user-name').textContent = status.user.displayName || status.user.username;
    adminLink.hidden = status.user.role !== 'ADMIN';
  } else {
    adminLink.hidden = true;
  }
}

for (const link of document.querySelectorAll('.nav a')) link.prepend(icon(NAV_ICON[link.dataset.route]));

const SIDEBAR_COLLAPSED_KEY = 'agenthub.sidebar.collapsed';
const sidebarToggle = document.getElementById('sidebar-toggle');
if (sidebarToggle) {
  sidebarToggle.append(icon('panelLeft', 17));
  const applySidebarState = collapsed => {
    shell.dataset.sidebarCollapsed = collapsed ? 'true' : 'false';
    sidebarToggle.setAttribute('aria-expanded', String(!collapsed));
    sidebarToggle.title = collapsed ? '展开左侧菜单' : '收起左侧菜单';
  };
  let collapsed = false;
  try { collapsed = localStorage.getItem(SIDEBAR_COLLAPSED_KEY) === 'true'; } catch { /* 隐私模式下默认展开 */ }
  applySidebarState(collapsed);
  sidebarToggle.addEventListener('click', () => {
    collapsed = !collapsed;
    applySidebarState(collapsed);
    try { localStorage.setItem(SIDEBAR_COLLAPSED_KEY, String(collapsed)); } catch { /* 忽略 */ }
  });
}
document.getElementById('sys-model-row').addEventListener('click', () => {
  if (!ctx.can('admin')) {
    toast('仅管理员可切换模型配置', 'error');
    return;
  }
  openModelSettings(ctx).catch(failure => toast(failure.message, 'error'));
});
document.getElementById('btn-password').addEventListener('click', () => {
  openChangePasswordDrawer();
});
document.getElementById('btn-logout').addEventListener('click', async () => {
  try { await api('/auth/logout', { method: 'POST' }); } catch { /* 忽略 */ }
  authState = { enabled: true, authenticated: false, user: null };
  store.data = null;
  paintAuth(authState);
  showLogin();
});
window.addEventListener('agenthub:unauthorized', () => {
  authState = { ...authState, enabled: true, authenticated: false, user: null };
  paintAuth(authState);
  showLogin();
});
window.addEventListener('hashchange', render);
(async () => {
  try {
    authState = await api('/auth/me');
    paintAuth(authState);
  } catch { /* 若后端不可达，交给后续 render 显示错误 */ }
  if (authState.enabled && !authState.authenticated) showLogin();
  else if (location.hash) render();
  else location.replace('#/chat');
})();
