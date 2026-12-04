/* 应用入口：路由、壳状态与全局上下文。 */
import { api } from './api.js';
import { h, icon, closeOverlay, loading, alert, drawer, field, input, toast } from './ui.js';
import { RunsList, RunDetail, openRunDrawer } from './views/runs.js';
import { SkillsList, SkillDetail } from './views/skills.js';
import { AgentsList, AgentDetail } from './views/agents.js';
import { Capabilities } from './views/capabilities.js';

const ROUTES = [
  { pattern: /^\/runs$/, nav: '/runs', title: '运行记录', subtitle: '发起任务，查看智能体的执行轨迹与输出', view: RunsList },
  { pattern: /^\/runs\/([^/]+)$/, nav: '/runs', title: '运行详情', view: RunDetail },
  { pattern: /^\/skills$/, nav: '/skills', title: '技能', subtitle: '技能包定义智能体如何使用能力，发布版本后可绑定到智能体', view: SkillsList },
  { pattern: /^\/skills\/([^/]+)$/, nav: '/skills', title: '技能详情', view: SkillDetail },
  { pattern: /^\/agents$/, nav: '/agents', title: '智能体', subtitle: '把技能版本与能力组合成一个可运行的助手', view: AgentsList },
  { pattern: /^\/agents\/([^/]+)$/, nav: '/agents', title: '智能体详情', view: AgentDetail },
  { pattern: /^\/capabilities$/, nav: '/capabilities', title: '能力接入', subtitle: '能力是智能体可调用的连接：HTTP 接口、数据库、MCP 服务', view: Capabilities },
];
const LEGACY = { run: '/runs', skills: '/skills', agents: '/agents', capabilities: '/capabilities' };
const NAV_ICON = { '/runs': 'runs', '/skills': 'skills', '/agents': 'agents', '/capabilities': 'plug' };

const content = document.getElementById('content');
const actions = document.getElementById('page-actions');
const store = { data: null, async load() { this.data = await api('/studio'); paintSystem(this.data); return this.data; } };

const ctx = {
  store,
  get data() { return store.data; },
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
  if (!path) return '/runs';
  if (LEGACY[path]) return LEGACY[path];
  return '/' + path;
}

let cleanup = null;
let token = 0;

async function render() {
  const current = ++token;
  cleanup?.(); cleanup = null;
  closeOverlay();
  const path = currentPath();
  const route = ROUTES.map(item => [item, item.pattern.exec(path)]).find(([, match]) => match);
  if (!route) { location.hash = '#/runs'; return; }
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

/* 模型运行时切换：从侧边栏模型状态行进入，保存后立即对后续运行生效。 */
async function openModelSettings(ctx) {
  const status = await api('/model-settings');
  const current = status.override ?? {
    mode: status.deployed.mode,
    modelName: status.deployed.modelName,
    dashScopeKeyRef: '',
    baseUrl: status.deployed.baseUrl,
    completionsPath: status.deployed.completionsPath,
    openAiKeyRef: '',
  };

  const modeSelect = h('select', { class: 'input', name: 'mode' },
    [['DEMO', '离线演示'], ['DASHSCOPE', 'DashScope'], ['OPENAI', 'OpenAI 兼容']].map(([value, label]) => h('option', { value }, label)));
  modeSelect.value = current.mode;
  const modelName = input('modelName', { value: current.modelName ?? '', required: false, maxlength: 120, placeholder: status.deployed.modelName || '如 qwen-max' });
  const dashRef = input('dashScopeKeyRef', { value: current.dashScopeKeyRef ?? '', required: false, maxlength: 64,
    placeholder: status.dashScopeKeyConfigured ? '留空使用部署配置的 Key' : '部署未配置 Key，填环境变量名' });
  const baseUrl = input('baseUrl', { value: current.baseUrl ?? '', required: false, maxlength: 300, placeholder: '如 https://api.example.com/v1' });
  const completionsPath = input('completionsPath', { value: current.completionsPath ?? '', required: false, maxlength: 300, placeholder: '/v1/chat/completions' });
  const openAiRef = input('openAiKeyRef', { value: current.openAiKeyRef ?? '', required: false, maxlength: 64,
    placeholder: status.openAiKeyConfigured ? '留空使用部署配置的 Key' : '部署未配置 Key，填环境变量名' });

  const keyHint = '引用名即部署配置中的属性名或环境变量名，真实密钥不经过页面。';
  const nameField = field('模型名称', modelName, { optional: '离线演示可留空' });
  const dashSection = h('div', { class: 'form-section' },
    h('h3', { class: 'section-title' }, 'DashScope'),
    field('DashScope Key 引用', dashRef, { hint: keyHint + (status.dashScopeKeyConfigured ? '部署已配置 Key，可留空。' : '部署未配置 Key，必须填写引用名。') }));
  const openAiSection = h('div', { class: 'form-section' },
    h('h3', { class: 'section-title' }, 'OpenAI 兼容'),
    field('Base URL', baseUrl),
    field('接口路径', completionsPath, { optional: '留空沿用部署配置' }),
    field('API Key 引用', openAiRef, { hint: keyHint + (status.openAiKeyConfigured ? '部署已配置 Key，可留空。' : '部署未配置 Key，必须填写引用名。') }));

  function sync() {
    const mode = modeSelect.value;
    nameField.hidden = mode === 'DEMO';
    dashSection.hidden = mode !== 'DASHSCOPE';
    openAiSection.hidden = mode !== 'OPENAI';
    modelName.required = mode !== 'DEMO';
    baseUrl.required = mode === 'OPENAI';
    dashSection.querySelectorAll('input').forEach(control => { control.disabled = mode !== 'DASHSCOPE'; });
    openAiSection.querySelectorAll('input').forEach(control => { control.disabled = mode !== 'OPENAI'; });
  }
  modeSelect.addEventListener('change', sync);
  sync();

  let panel = null;
  const reset = async () => {
    try {
      await api('/model-settings', { method: 'DELETE' });
      panel?.close();
      await ctx.load();
      toast('已恢复部署默认模型配置');
    } catch (failure) { toast(failure.message, 'error'); }
  };

  panel = drawer({
    title: '模型配置',
    description: '在离线演示、DashScope 与 OpenAI 兼容之间切换，保存后对后续运行立即生效，重启后恢复部署默认。',
    content: [
      field('运行模式', h('div', { class: 'select' }, modeSelect)),
      nameField, dashSection, openAiSection,
      h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '部署默认'),
        h('p', { class: 'field-hint' }, '部署配置由启动环境注入。恢复默认会清除本次运行时切换。'),
        h('div', { style: { display: 'flex' } },
          h('button', { class: 'btn secondary', type: 'button', onclick: reset }, icon('refresh'), '恢复部署默认'))),
    ],
    submitText: '保存并切换',
    async onSubmit(form) {
      await api('/model-settings', {
        method: 'PUT',
        body: {
          mode: form.get('mode'),
          modelName: form.get('modelName') ?? '',
          dashScopeKeyRef: form.get('dashScopeKeyRef') ?? '',
          baseUrl: form.get('baseUrl') ?? '',
          completionsPath: form.get('completionsPath') ?? '',
          openAiKeyRef: form.get('openAiKeyRef') ?? '',
        },
      });
      await ctx.load();
      toast('模型配置已切换，后续运行立即生效');
    },
  });
}

function paintSystem(data) {
  const model = document.getElementById('sys-model');
  const names = { DEMO: '离线演示模型', DASHSCOPE: data.model, OPENAI: data.model };
  model.textContent = (names[data.mode] ?? data.model ?? data.mode) + (data.modelOverridden ? ' ·已切换' : '');
  model.title = data.modelOverridden ? `运行时已切换为 ${names[data.mode] ?? data.model}，重启后恢复部署配置` :
    (data.mode === 'DEMO' ? '未配置模型，运行使用离线演示' : `模型 ${data.model}（${data.mode === 'OPENAI' ? 'OpenAI 兼容' : 'DashScope'}）`);
  document.getElementById('sys-model-dot').dataset.tone = data.mode === 'DEMO' ? 'warn' : 'ok';
  const sources = data.externalSources ?? {};
  document.getElementById('sys-connections').replaceChildren(...['HTTP', 'JDBC', 'MCP'].map(kind => {
    const key = kind.toLowerCase();
    return h('span', { class: 'conn', 'data-tone': sources[key] ? 'ok' : '', title: sources[key] ? `${kind} 外部连接已配置` : `${kind} 外部连接未配置` },
      h('span', { class: 'dot', 'data-tone': sources[key] ? 'ok' : '' }), kind);
  }));
}

for (const link of document.querySelectorAll('.nav a')) link.prepend(icon(NAV_ICON[link.dataset.route]));
document.getElementById('sys-model-row').addEventListener('click', () => {
  openModelSettings(ctx).catch(failure => toast(failure.message, 'error'));
});
window.addEventListener('hashchange', render);
if (location.hash) render(); else location.replace('#/runs');
