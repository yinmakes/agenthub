/* 应用入口：路由、壳状态与全局上下文。 */
import { api } from './api.js';
import { h, icon, closeOverlay, loading, alert } from './ui.js';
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

function paintSystem(data) {
  const model = document.getElementById('sys-model');
  const names = { DEMO: '离线演示模型', DASHSCOPE: data.model, OPENAI: data.model };
  model.textContent = names[data.mode] ?? data.model ?? data.mode;
  model.title = data.mode === 'DEMO' ? '未配置模型，运行使用离线演示' : `模型 ${data.model}（${data.mode === 'OPENAI' ? 'OpenAI 兼容' : 'DashScope'}）`;
  document.getElementById('sys-model-dot').dataset.tone = data.mode === 'DEMO' ? 'warn' : 'ok';
  const sources = data.externalSources ?? {};
  document.getElementById('sys-connections').replaceChildren(...['HTTP', 'JDBC', 'MCP'].map(kind => {
    const key = kind.toLowerCase();
    return h('span', { class: 'conn', 'data-tone': sources[key] ? 'ok' : '', title: sources[key] ? `${kind} 外部连接已配置` : `${kind} 外部连接未配置` },
      h('span', { class: 'dot', 'data-tone': sources[key] ? 'ok' : '' }), kind);
  }));
}

for (const link of document.querySelectorAll('.nav a')) link.prepend(icon(NAV_ICON[link.dataset.route]));
window.addEventListener('hashchange', render);
if (location.hash) render(); else location.replace('#/runs');
