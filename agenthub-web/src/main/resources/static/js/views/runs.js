/* 运行记录：列表、详情与新建运行抽屉。 */
import { api } from '../api.js';
import {
  h, icon, badge, statusText, statusTone, isActive, relativeTime, absoluteTime, drawer, field, select, textarea,
  empty, notFound, markdown, alert, copyText, toast,
} from '../ui.js';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const SHORT = id => id.slice(0, 8);

export function openRunDrawer(ctx, prefill = {}) {
  const data = ctx.data;
  if (!data.agents.length) {
    ctx.navigate('/agents');
    return;
  }
  const counter = h('span', { class: 'opt' }, `${(prefill.task ?? '').length} / 4000`);
  const task = textarea('task', prefill.task ?? '', {
    rows: 5, maxlength: 4000, placeholder: '描述要让智能体完成的任务，例如：名字里带“报警”的报表有哪些？',
    oninput: () => { counter.textContent = `${task.value.length} / 4000`; },
  });
  drawer({
    title: '新建运行',
    description: '运行使用发起时智能体绑定的技能版本与能力，结果会保存在运行记录中。',
    submitText: '运行',
    busyText: '正在提交…',
    content: h('div', {},
      field('智能体', select('agentId', data.agents.map(agent => [agent.id, agent.name]), prefill.agentId ?? data.agents[0].id)),
      field('技能草稿', select('draftName',
        [['', '使用智能体已绑定的发布版本'], ...data.drafts.map(draft => [draft.name, `${draft.name}（试跑）`])],
        prefill.draftName ?? '', { required: false }),
      { optional: '可选', hint: '选择草稿即试跑：只使用内置演示能力，不访问外部连接。' }),
      field('任务', task, { optional: counter })),
    onSubmit: async form => {
      if (!form.get('task').trim()) throw new Error('请填写任务内容');
      const run = await api('/runs', { method: 'POST', body: Object.fromEntries(form) });
      ctx.navigate('/runs/' + run.id);
    },
  });
}

const FILTERS = {
  ALL: () => true,
  ACTIVE: status => isActive(status),
  SUCCEEDED: status => status === 'SUCCEEDED',
  FAILED: status => status === 'FAILED' || status === 'INTERRUPTED',
};

export function RunsList(el, ctx) {
  ctx.setActions(h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer() }, icon('plus'), '新建运行'));

  const state = { query: '', filter: 'ALL' };
  const search = h('input', {
    class: 'input', type: 'search', placeholder: '搜索任务或智能体', 'aria-label': '搜索运行记录',
    oninput: () => { state.query = search.value; paint(); },
  });
  const counts = {};
  const chips = h('div', { class: 'chips', role: 'group', 'aria-label': '按状态筛选' },
    [['ALL', '全部'], ['ACTIVE', '进行中'], ['SUCCEEDED', '已完成'], ['FAILED', '失败']].map(([key, label]) => {
      counts[key] = h('span', { class: 'count' });
      const chip = h('button', {
        class: 'chip', type: 'button', 'aria-pressed': key === state.filter,
        onclick: () => {
          state.filter = key;
          for (const other of chips.children) other.setAttribute('aria-pressed', other === chip ? 'true' : 'false');
          paint();
        },
      }, label, counts[key]);
      return chip;
    }));
  const tbody = h('tbody');
  const cardBody = h('div', { class: 'card-body flush' });
  const card = h('section', { class: 'card' }, cardBody);

  el.append(
    h('div', { class: 'toolbar' }, h('div', { class: 'toolbar-group' },
      h('div', { class: 'search' }, icon('search'), search), chips)),
    card);

  function paint() {
    const runs = ctx.data.runs;
    for (const [key, test] of Object.entries(FILTERS)) counts[key].textContent = runs.filter(run => test(run.status)).length;
    if (!runs.length) {
      cardBody.replaceChildren(empty('runs', '还没有运行记录', '选择一个智能体并发起任务，执行轨迹和输出会显示在这里。',
        h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer() }, icon('plus'), '新建运行')));
      return;
    }
    const query = state.query.trim().toLowerCase();
    const list = runs.filter(run => FILTERS[state.filter](run.status)
      && (!query || run.task.toLowerCase().includes(query) || (run.agentName ?? '').toLowerCase().includes(query)));
    tbody.replaceChildren(...list.map(run => h('tr', {},
      h('td', {}, h('a', { class: 'cell-main truncate', href: '#/runs/' + run.id, title: run.task }, run.task)),
      h('td', {}, h('span', { class: 'truncate', title: run.agentName }, run.agentName ?? '—')),
      h('td', {}, badge(run.status)),
      h('td', {}, h('span', { class: 'muted' }, run.model ?? '—')),
      h('td', {}, h('span', { class: 'cell-time', title: absoluteTime(run.createdAt) }, relativeTime(run.createdAt))))));
    if (!list.length) {
      tbody.append(h('tr', {}, h('td', { colspan: 5 }, empty('search', '没有匹配的运行记录', '调整搜索关键词或状态筛选。'))));
    }
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
      h('thead', {}, h('tr', {}, h('th', {}, '任务'), h('th', {}, '智能体'), h('th', {}, '状态'), h('th', {}, '模型'), h('th', {}, '时间'))),
      tbody)));
  }

  let timer;
  async function tick() {
    try { await ctx.load(); paint(); } catch { /* 下一轮再试 */ }
    schedule();
  }
  function schedule() {
    clearTimeout(timer);
    if (ctx.data.runs.some(run => isActive(run.status))) timer = setTimeout(tick, 4000);
  }
  paint();
  schedule();
  return () => clearTimeout(timer);
}

const TRACE_ICON = { ok: 'check', err: 'x', warn: 'alert', info: 'loading' };

function metaItem(label, value) {
  return h('div', {}, h('dt', {}, label), h('dd', {}, value));
}

export async function RunDetail(el, ctx, [id]) {
  let run;
  try { run = await api('/runs/' + id); }
  catch { el.append(notFound('这条运行记录', '#/runs', '运行记录')); return; }

  const status = h('span');
  const meta = h('dl', { class: 'meta' });
  const detailActions = h('div', { class: 'detail-actions' });
  const output = h('div', { class: 'output-body' });
  const trace = h('ol', { class: 'timeline' });
  const traceCount = h('span', { class: 'count' });

  function paint(current) {
    const { agent, release } = current.spec;
    ctx.setTitle('运行详情', current.task);
    status.replaceChildren(badge(current.status));
    meta.replaceChildren(
      metaItem('智能体', h('a', { href: '#/agents/' + agent.id }, agent.name)),
      metaItem('技能', h('a', { href: '#/skills/' + encodeURIComponent(release.name) }, release.name), ` · ${SHORT(release.id)}`),
      metaItem('模型', current.model ?? '—'),
      metaItem('发起时间', absoluteTime(current.createdAt)),
      metaItem('运行标识', h('span', { class: 'copy mono' }, SHORT(current.id),
        h('button', { type: 'button', 'aria-label': '复制完整运行标识', title: '复制完整标识', onclick: () => copyText(current.id) }, icon('copy', 13)))));
    detailActions.replaceChildren(...[
      h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer({ agentId: agent.id, task: current.task }) }, icon('refresh'), '重新运行'),
      current.output && h('button', { class: 'btn secondary', onclick: () => copyText(current.output, '输出已复制') }, icon('copy'), '复制输出')].filter(Boolean));

    output.replaceChildren();
    if (current.error) output.append(alert('err', current.error));
    if (current.output) output.append(markdown(current.output));
    else if (isActive(current.status)) {
      output.append(h('div', { class: 'pending' }, h('span', { class: 'spinner' }),
        current.trace.length ? '工具已返回，等待模型继续处理…' : '模型正在处理任务…'));
    } else if (!current.error) output.append(h('div', { class: 'muted' }, '本次运行没有输出。'));

    traceCount.textContent = `${current.trace.length} 次调用`;
    trace.replaceChildren(...current.trace.map(event => {
      const tone = statusTone(event.status);
      return h('li', { class: 'step', 'data-tone': tone },
        h('span', { class: 'step-icon' }, icon(TRACE_ICON[tone] ?? 'info', 13)),
        h('span', { class: 'step-name mono' }, event.tool),
        h('span', { class: 'step-status' }, statusText(event.status)));
    }));
    if (!current.trace.length) trace.append(h('li', { class: 'trace-empty' }, '尚未调用工具'));
  }

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/runs' }, icon('chevronLeft'), '运行记录'),
    h('div', { class: 'detail-title-row' },
      h('div', {}, status, h('h2', { class: 'detail-title' }, run.task)),
      detailActions),
    meta,
    h('div', { class: 'run-layout' },
      h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '输出')), output),
      h('aside', { class: 'card' }, h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '执行轨迹', traceCount)), trace))));
  paint(run);

  let alive = true;
  (async () => {
    while (alive && isActive(run.status)) {
      await sleep(1200);
      if (!alive) return;
      try {
        run = await api('/runs/' + id);
        paint(run);
      } catch (failure) {
        toast(failure.message, 'error');
        return;
      }
    }
    if (alive) ctx.load().catch(() => {});
  })();
  return () => { alive = false; };
}
