/* 智能体：列表、详情与新建抽屉。 */
import { api } from '../api.js';
import {
  h, icon, tag, kindTag, relativeTime, absoluteTime, badge, drawer, field, select, input, textarea, empty, notFound, alert, toast,
} from '../ui.js';

const SHORT = id => id.slice(0, 8);

function openCreate(ctx) {
  const data = ctx.data;
  if (!data.releases.length) { toast('还没有已发布的技能版本，请先发布技能', 'error'); return; }
  const releases = [...data.releases].sort((a, b) => b.publishedAt.localeCompare(a.publishedAt));
  const checks = data.capabilities.map(capability => h('label', { class: 'check' },
    h('input', { type: 'checkbox', name: 'capabilityIds', value: capability.id }),
    h('span', { class: 'check-id' }, capability.id),
    kindTag(capability.kind),
    h('span', { class: 'check-desc', title: capability.description }, capability.description)));
  drawer({
    title: '新建智能体',
    description: '智能体由系统指令、一个技能版本和一组允许调用的能力组成。',
    submitText: '创建',
    content: h('div', { class: 'form' },
      field('名称', input('name', { placeholder: '报表核验助手', maxlength: 80 })),
      field('系统指令', textarea('instructions', '', { rows: 5, maxlength: 4000, placeholder: '描述智能体的角色、回答范围和约束' })),
      field('技能版本', select('releaseId', releases.map(release => [release.id, `${release.name} · ${SHORT(release.id)} · ${relativeTime(release.publishedAt)}`]), releases[0].id),
        { hint: '智能体运行时使用该版本发布时的技能包内容。' }),
      field('允许调用的能力', data.capabilities.length
        ? h('div', { class: 'check-list' }, checks)
        : h('div', { class: 'check-list' }, h('div', { class: 'check empty' }, '还没有登记能力')),
        { optional: '可多选', hint: '数据库类能力最多绑定一个；技能包含查询定义时必须绑定数据源。' })),
    onSubmit: async form => {
      const payload = Object.fromEntries([...form.entries()].filter(([, value]) => typeof value === 'string'));
      payload.capabilityIds = form.getAll('capabilityIds');
      const agent = await api('/agents', { method: 'POST', body: payload });
      await ctx.load();
      ctx.navigate('/agents/' + agent.id);
      toast('智能体已创建');
    },
  });
}

function releaseName(data, releaseId) {
  const release = data.releases.find(item => item.id === releaseId);
  return release ? release.name : releaseId;
}

export function AgentsList(el, ctx) {
  ctx.setActions(h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建智能体'));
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
        h('button', { class: 'btn primary', onclick: () => openCreate(ctx) }, icon('plus'), '新建智能体')));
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
        }, icon('play', 13), '运行'))))));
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
  ctx.setActions(h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer({ agentId: agent.id }) }, icon('play'), '运行'));

  const release = data.releases.find(item => item.id === agent.releaseId);
  const runs = data.runs.filter(run => run.agentId === agent.id).slice(0, 8);
  const capabilities = agent.capabilityIds.map(capabilityId => data.capabilities.find(item => item.id === capabilityId) ?? { id: capabilityId, kind: 'HTTP', description: '', source: 'unknown' });

  const totalRuns = data.runs.filter(run => run.agentId === agent.id).length;
  const sourceLabel = value => (value === 'demo' ? '内置演示' : value === 'external' ? '外部连接' : value);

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
          h('div', { class: 'item-desc' }, capability.description || '无描述')),
        tag(sourceLabel(capability.source), 'neutral'))))
      : alert('warn', '没有绑定能力，智能体只能依靠模型自身回答。')));

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/agents' }, icon('chevronLeft'), '智能体'),
    h('div', { class: 'detail-title-row' }, h('h2', { class: 'detail-title' }, agent.name)),
    h('div', { class: 'grid-2' },
      h('div', { class: 'stack' }, instructionCard, runsCard),
      h('div', { class: 'stack' }, releaseCard, capabilityCard))));
}
