/* 智能体：列表、详情与新建、编辑抽屉。 */
import { api } from '../api.js';
import {
  h, icon, tag, kindTag, relativeTime, absoluteTime, badge, drawer, confirmDialog, field, input, textarea, empty, notFound, alert, toast,
} from '../ui.js';

const SHORT = id => id.slice(0, 8);
const GRANT_KEY = 'agenthub.agent.grants';
const KIND_GROUP = { JDBC: '数据库', HTTP: 'HTTP 接口', MCP: 'MCP 工具' };

function readGrants() {
  try { return JSON.parse(localStorage.getItem(GRANT_KEY) || 'null'); } catch { return null; }
}

function openEditor(ctx, agent) {
  const data = ctx.data;
  const editing = !!agent;
  if (!data.releases.length) { toast('还没有已发布的技能版本，请先发布技能', 'error'); return; }
  const releases = [...data.releases].sort((a, b) => b.publishedAt.localeCompare(a.publishedAt));
  const saved = editing ? null : readGrants();
  const wantedRelease = editing ? agent.releaseId : saved?.releaseId;
  const rememberedRelease = releases.some(release => release.id === wantedRelease) ? wantedRelease : releases[0].id;
  const rememberedCaps = new Set(editing
    ? agent.capabilityIds
    : (Array.isArray(saved?.capabilityIds) ? saved.capabilityIds : [])
      .filter(id => data.capabilities.some(capability => capability.id === id)));

  const grantRow = (control, id, desc, search) => h('label', { class: 'check', 'data-search': (search || `${id} ${desc}`).toLowerCase() },
    control, h('span', { class: 'check-id' }, id), h('span', { class: 'check-desc', title: desc }, desc));
  const group = (title, rows) => h('section', { class: 'check-group' }, h('h3', { class: 'check-group-title' }, title), rows);

  const releaseGroup = group('技能（单选）', releases.map(release => grantRow(
    h('input', { type: 'radio', name: 'releaseId', value: release.id, checked: release.id === rememberedRelease }),
    release.name, `${SHORT(release.id)} · ${relativeTime(release.publishedAt)}`, `技能 ${release.name}`)));

  const kindGroups = new Map();
  for (const capability of data.capabilities) {
    const title = KIND_GROUP[capability.kind] || capability.kind;
    if (!kindGroups.has(title)) kindGroups.set(title, []);
    kindGroups.get(title).push(grantRow(
      h('input', { type: 'checkbox', name: 'capabilityIds', value: capability.id, checked: rememberedCaps.has(capability.id) }),
      capability.id, capability.description, `${capability.kind} ${title} ${capability.id} ${capability.description}`));
  }
  const capabilitySections = [...kindGroups.entries()].map(([title, rows]) => group(title, rows));

  const count = h('div', { class: 'grant-count' });
  const groups = h('div', { class: 'check-list grant-groups' }, releaseGroup, ...capabilitySections);
  const filter = input('grantFilter', { type: 'search', placeholder: '筛选技能或能力', required: false });
  filter.setAttribute('aria-label', '筛选技能或能力');

  function selectedCount() {
    return groups.querySelectorAll('input[name="capabilityIds"]:checked').length;
  }
  function refreshCount() {
    count.textContent = `已选 1 个技能版本、${selectedCount()} 项能力` + (editing ? '。' : '，勾选状态会记住。');
  }
  function remember() {
    if (!editing) {
      const releaseId = groups.querySelector('input[name="releaseId"]:checked')?.value;
      const capabilityIds = [...groups.querySelectorAll('input[name="capabilityIds"]:checked')].map(box => box.value);
      try { localStorage.setItem(GRANT_KEY, JSON.stringify({ releaseId, capabilityIds })); } catch { /* 隐私模式下仅本次生效 */ }
    }
    refreshCount();
  }
  filter.addEventListener('input', () => {
    const query = filter.value.trim().toLowerCase();
    for (const section of groups.querySelectorAll('.check-group')) {
      let visible = 0;
      for (const row of section.querySelectorAll('.check')) {
        const show = !query || row.dataset.search.includes(query);
        row.hidden = !show;
        if (show) visible += 1;
      }
      section.hidden = !visible;
    }
  });
  groups.addEventListener('change', remember);
  refreshCount();

  drawer({
    title: editing ? '编辑智能体' : '新建智能体',
    description: editing
      ? '修改对之后发起的运行生效；已完成的运行保留当时的配置快照。'
      : '智能体由系统指令、一个技能版本和一组允许调用的能力组成。',
    submitText: editing ? '保存' : '创建',
    content: h('div', { class: 'form' },
      field('名称', input('name', { value: agent?.name ?? '', placeholder: '报表核验助手', maxlength: 80 })),
      field('系统指令', textarea('instructions', agent?.instructions ?? '', { rows: 5, maxlength: 4000, placeholder: '描述智能体的角色、回答范围和约束' })),
      field('能力授权', h('div', { class: 'grant-picker' }, filter, groups,
        data.capabilities.length ? null : h('div', { class: 'grant-count' }, '还没有登记能力，可先在能力接入中登记。'), count),
        { hint: '技能版本单选，能力可多选；数据库类能力最多绑定一个，技能包含查询定义时必须绑定数据源。' })),
    onSubmit: async form => {
      const payload = {
        name: form.get('name'), instructions: form.get('instructions'), releaseId: form.get('releaseId'),
        capabilityIds: form.getAll('capabilityIds'),
      };
      if (editing) {
        await api('/agents/' + encodeURIComponent(agent.id), { method: 'PUT', body: payload });
        await ctx.load();
        ctx.rerender();
        toast('智能体已更新');
        return;
      }
      const created = await api('/agents', { method: 'POST', body: payload });
      await ctx.load();
      ctx.navigate('/agents/' + created.id);
      toast('智能体已创建');
    },
  });
}

async function remove(ctx, agent, after) {
  const confirmed = await confirmDialog({
    title: '删除智能体',
    message: `删除「${agent.name}」后无法恢复。历史运行记录保留当时的配置快照，不受影响。`,
    confirmText: '删除',
    danger: true,
  });
  if (!confirmed) return;
  try {
    await api('/agents/' + encodeURIComponent(agent.id), { method: 'DELETE' });
    await ctx.load();
    after();
    toast('智能体已删除');
  } catch (failure) { toast(failure.message, 'error'); }
}

function releaseName(data, releaseId) {
  const release = data.releases.find(item => item.id === releaseId);
  return release ? release.name : releaseId;
}

export function AgentsList(el, ctx) {
  const canBuild = ctx.can('build');
  if (canBuild) {
    ctx.setActions(h('button', { class: 'btn primary', onclick: () => openEditor(ctx) }, icon('plus'), '新建智能体'));
  }
  const state = { query: '' };
  const search = h('input', {
    class: 'input', type: 'search', placeholder: '搜索智能体', 'aria-label': '搜索智能体',
    oninput: () => { state.query = search.value; paint(); },
  });
  const cardBody = h('div', { class: 'card-body flush' });
  el.append(h('div', { class: 'toolbar' }, h('div', { class: 'toolbar-group' }, h('div', { class: 'search' }, icon('search'), search))),
    h('section', { class: 'card' }, cardBody));

  function paint() {
    const data = ctx.data;
    if (!data.agents.length) {
      cardBody.replaceChildren(empty('agents', '还没有智能体', '智能体把技能版本与能力组合成一个可运行的助手。',
        canBuild ? h('button', { class: 'btn primary', onclick: () => openEditor(ctx) }, icon('plus'), '新建智能体') : null));
      return;
    }
    const query = state.query.trim().toLowerCase();
    const list = data.agents.filter(agent => !query || agent.name.toLowerCase().includes(query));
    const table = h('table', { class: 'table' },
      h('thead', {}, h('tr', {}, h('th', {}, '名称'), h('th', {}, '技能版本'), h('th', {}, '能力'), h('th', { class: 'cell-actions' }, '操作'))),
      h('tbody', {}, list.map(agent => h('tr', {},
        h('td', {}, h('a', { class: 'cell-main truncate', href: '#/agents/' + agent.id }, agent.name),
          h('div', { class: 'cell-sub truncate' }, agent.instructions)),
        h('td', {}, h('span', { class: 'mono' }, releaseName(data, agent.releaseId)), h('div', { class: 'cell-sub' }, SHORT(agent.releaseId))),
        h('td', {}, agent.capabilityIds.length
          ? h('div', { class: 'item-title' }, agent.capabilityIds.map(id => {
            const capability = data.capabilities.find(item => item.id === id);
            return capability ? kindTag(capability.kind) : tag(id, 'neutral');
          }))
          : h('span', { class: 'muted' }, '未绑定')),
        h('td', { class: 'cell-actions' }, h('button', {
          class: 'btn sm secondary', onclick: () => ctx.openRunDrawer({ agentId: agent.id }),
        }, icon('play', 13), '运行'),
        canBuild && h('button', { class: 'btn sm secondary', onclick: () => openEditor(ctx, agent) }, '编辑'),
        canBuild && h('button', { class: 'btn sm ghost', onclick: () => remove(ctx, agent, () => ctx.rerender()) }, '删除'))))));
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, table));
    if (!list.length) cardBody.replaceChildren(empty('search', '没有匹配的智能体', '调整搜索关键词。'));
  }
  paint();
}

export function AgentDetail(el, ctx, [id]) {
  const data = ctx.data;
  const agent = data.agents.find(item => item.id === id);
  if (!agent) { el.append(notFound('这个智能体', '#/agents', '智能体列表')); return; }
  ctx.setTitle('智能体详情', agent.name);
  const canBuild = ctx.can('build');
  ctx.setActions(
    h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer({ agentId: agent.id }) }, icon('play'), '运行'),
    ...(canBuild ? [
      h('button', { class: 'btn secondary', onclick: () => openEditor(ctx, agent) }, '编辑'),
      h('button', { class: 'btn ghost', onclick: () => remove(ctx, agent, () => ctx.navigate('/agents')) }, '删除'),
    ] : []));

  const release = data.releases.find(item => item.id === agent.releaseId);
  const runs = data.runs.filter(run => run.agentId === agent.id).slice(0, 8);
  const capabilities = agent.capabilityIds.map(capabilityId => data.capabilities.find(item => item.id === capabilityId) ?? { id: capabilityId, kind: 'HTTP', description: '', source: 'unknown' });

  const totalRuns = data.runs.filter(run => run.agentId === agent.id).length;

  const instructionCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '系统指令')),
    h('div', { class: 'card-body' }, h('p', { class: 'detail-desc' }, agent.instructions)));

  const runsCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '最近运行', h('span', { class: 'count' }, `${totalRuns} 次`))),
    h('div', { class: 'card-body flush' }, runs.length
      ? h('div', { class: 'item-list' }, runs.map(run => h('a', { class: 'item', href: '#/runs/' + run.id },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title truncate' }, run.task),
          h('div', { class: 'item-desc' }, relativeTime(run.createdAt))),
        badge(run.status))))
      : h('div', { class: 'trace-empty' }, '还没有运行记录')));

  const releaseCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '技能版本')),
    h('div', { class: 'card-body' }, release
      ? h('div', {},
        h('div', { class: 'item-title' }, h('a', { class: 'mono', href: '#/skills/' + encodeURIComponent(release.name) }, release.name)),
        h('div', { class: 'item-desc mono', style: { marginTop: '6px' } }, release.id),
        h('div', { class: 'item-desc' }, '发布于 ', absoluteTime(release.publishedAt)),
        release.description && h('p', { class: 'item-desc', style: { marginTop: '10px' } }, release.description))
      : h('span', { class: 'muted' }, '版本不存在或已删除')));

  const capabilityCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '允许调用的能力', h('span', { class: 'count' }, `${capabilities.length} 个`))),
    h('div', { class: 'card-body flush' }, capabilities.length
      ? h('div', { class: 'item-list' }, capabilities.map(capability => h('div', { class: 'item' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, kindTag(capability.kind), h('span', { class: 'mono' }, capability.id)),
          h('div', { class: 'item-desc' }, capability.description || '无描述')))))
      : alert('warn', '没有绑定能力，智能体只能依靠模型自身回答。')));

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/agents' }, icon('chevronLeft'), '智能体'),
    h('div', { class: 'detail-title-row' }, h('h2', { class: 'detail-title' }, agent.name)),
    h('div', { class: 'grid-2' },
      h('div', { class: 'stack' }, instructionCard, runsCard),
      h('div', { class: 'stack' }, releaseCard, capabilityCard))));
}
