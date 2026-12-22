/* 运行记录：列表、详情与新建运行抽屉。 */
import { api } from '../api.js';
import {
  h, icon, badge, tag, statusText, statusTone, isActive, relativeTime, absoluteTime, formatDuration, formatTokens,
  drawer, field, select, textarea, empty, notFound, markdown, alert, copyText, toast,
} from '../ui.js';
import { openCaseFromRunDrawer } from './evals.js';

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
      field('智能体', select('agentId', data.agents.map(agent => [agent.id, agent.sandboxEnabled ? `${agent.name}（Docker 沙箱）` : agent.name]), prefill.agentId ?? data.agents[0].id)),
      ctx.can('build') ? field('技能草稿', select('draftName',
        [['', '使用智能体已绑定的发布版本'], ...data.drafts.map(draft => [draft.name, `${draft.name}（试跑）`])],
        prefill.draftName ?? '', { required: false }),
      { optional: '可选', hint: '选择草稿即试跑：只使用内置演示能力，不访问外部连接。' }) : null,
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
  FAILED: status => status === 'FAILED' || status === 'INTERRUPTED' || status === 'CANCELLED',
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
      h('td', {}, h('span', { class: 'muted mono' }, formatDuration(run.durationMs))),
      h('td', {}, h('span', { class: 'muted mono' }, formatTokens(run.totalTokens))),
      h('td', {}, h('span', { class: 'muted' }, run.model ?? '—')),
      h('td', {}, h('span', { class: 'cell-time', title: absoluteTime(run.createdAt) }, relativeTime(run.createdAt))))));
    if (!list.length) {
      tbody.append(h('tr', {}, h('td', { colspan: 7 }, empty('search', '没有匹配的运行记录', '调整搜索关键词或状态筛选。'))));
    }
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
      h('thead', {}, h('tr', {}, h('th', {}, '任务'), h('th', {}, '智能体'), h('th', {}, '状态'), h('th', {}, '耗时'), h('th', {}, 'Token'), h('th', {}, '模型'), h('th', {}, '时间'))),
      tbody)));
  }

  let timer;
  async function tick() {
    try {
      ctx.data.runs = await api('/runs?limit=25');
      paint();
    } catch { /* 下一轮再试 */ }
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
  const childSection = h('section', { class: 'card', hidden: true });
  const trace = h('ol', { class: 'timeline' });
  const traceCount = h('span', { class: 'count' });
  let streamReplyId = null;
  let streamBuffer = '';

  function paint(current) {
    const agent = current.spec?.agent;
    const release = current.spec?.release;
    ctx.setTitle('运行详情', current.task);
    status.replaceChildren(badge(current.status));
    const metaItems = [];
    if (agent) metaItems.push(metaItem('智能体', h('a', { href: '#/agents/' + agent.id }, agent.name)));
    if (release) {
      const versionLabel = release.id ? ` · ${SHORT(release.id)}` : ' · 草稿试跑';
      metaItems.push(metaItem('技能', h('span', {},
        h('a', { href: '#/skills/' + encodeURIComponent(release.name) }, release.name),
        h('span', { class: 'muted' }, versionLabel))));
    }
    const modelCalls = current.trace.filter(event => event.kind === 'MODEL').length;
    const toolCalls = current.trace.filter(event => (event.kind ?? 'TOOL') === 'TOOL').length;
    const tokenText = current.totalTokens !== null && current.totalTokens !== undefined
      ? `${formatTokens(current.totalTokens)}（入 ${formatTokens(current.inputTokens)} / 出 ${formatTokens(current.outputTokens)}）`
      : '—';
    if (current.parentRunId) {
      metaItems.push(metaItem('所属父运行', h('a', { href: '#/runs/' + encodeURIComponent(current.parentRunId) },
        `返回父运行（${SHORT(current.parentRunId)}）`)));
    }
    if (current.childRuns?.length) {
      metaItems.push(metaItem('委派专家', `${current.childRuns.length} 次子运行`));
    }
    metaItems.push(
      metaItem('模型', current.model ?? '—'),
      metaItem('总耗时', h('span', { class: 'mono' }, formatDuration(current.durationMs))),
      metaItem('Token 用量', h('span', { class: 'mono' }, tokenText)),
      metaItem('调用次数', `${modelCalls} 模型 / ${toolCalls} 工具`),
      metaItem('发起时间', absoluteTime(current.createdAt)),
      metaItem('运行标识', h('span', { class: 'copy mono' }, SHORT(current.id),
        h('button', { type: 'button', 'aria-label': '复制完整运行标识', title: '复制完整标识', onclick: () => copyText(current.id) }, icon('copy', 13)))));
    meta.replaceChildren(...metaItems);
    detailActions.replaceChildren(...[
      isActive(current.status) && h('button', {
        class: 'btn secondary',
        onclick: async event => {
          const btn = event.currentTarget;
          btn.disabled = true;
          try {
            run = await api('/runs/' + encodeURIComponent(current.id) + '/cancel', { method: 'POST' });
            streamBuffer = '';
            paint(run);
            toast('已取消运行');
            ctx.load().catch(() => {});
          } catch (failure) {
            toast(failure.message, 'error');
            btn.disabled = false;
          }
        },
      }, icon('stop', 14), '取消运行'),
      agent && h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer({ agentId: agent.id, task: current.task }) }, icon('refresh'), '重新运行'),
      agent && ctx.can('build') && !isActive(current.status) && h('button', { class: 'btn secondary', onclick: () => openCaseFromRunDrawer(ctx, current).catch(f => toast(f.message, 'error')) }, icon('evals', 14), '转为评测用例'),
      current.output && h('button', { class: 'btn secondary', onclick: () => copyText(current.output, '输出已复制') }, icon('copy'), '复制输出')].filter(Boolean));

    output.replaceChildren();
    if (current.error) output.append(alert('err', current.error));
    if (current.output) output.append(markdown(current.output));
    else if (isActive(current.status) && streamBuffer) {
      output.append(h('div', { class: 'pending' }, h('span', { class: 'spinner' }), '正在流式生成…'));
      output.append(markdown(streamBuffer));
    } else if (isActive(current.status)) {
      output.append(h('div', { class: 'pending' }, h('span', { class: 'spinner' }),
        current.trace.length ? '工具已返回，等待模型继续处理…' : '模型正在处理任务…'));
    } else if (!current.error) output.append(h('div', { class: 'muted' }, '本次运行没有输出。'));

    const childRuns = current.childRuns ?? [];
    childSection.hidden = childRuns.length === 0;
    if (childRuns.length) {
      childSection.replaceChildren(
        h('div', { class: 'card-head' },
          h('div', { class: 'card-title' }, '委派子专家运行', h('span', { class: 'count' }, `${childRuns.length} 次`))),
        h('div', { class: 'card-body flush' },
          h('div', { class: 'child-runs-list' }, childRuns.map(child => h('a', {
            class: 'child-run-row',
            href: '#/runs/' + encodeURIComponent(child.id),
          },
          h('div', { class: 'child-run-main' },
            h('div', { class: 'child-run-title' },
              tag('专家', 'info'),
              h('strong', {}, child.agentName || child.agentId || '子智能体'),
              child.model ? h('span', { class: 'muted mono', style: { fontSize: '12px' } }, child.model) : null),
            h('div', { class: 'child-run-task truncate', title: child.task }, child.task)),
          h('div', { class: 'child-run-meta mono' },
            h('span', { class: 'muted' }, formatDuration(child.durationMs)),
            child.totalTokens !== null && child.totalTokens !== undefined
              ? h('span', { class: 'muted' }, `${formatTokens(child.totalTokens)} tok`)
              : null,
            badge(child.status)))))));
    }

    traceCount.textContent = `${current.trace.length} 步`;
    trace.replaceChildren(...current.trace.map(renderTraceStep));
    if (!current.trace.length) trace.append(h('li', { class: 'trace-empty' }, '尚未产生执行轨迹'));
  }

  function downloadCsv(text, filename) {
    const blob = new Blob(['\uFEFF' + text], { type: 'text/csv;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const link = h('a', { href: url, download: filename });
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    toast('已开始下载 CSV');
  }

  function isCsvOutput(event) {
    if (event.tool !== 'util_format_table' || !event.output) return false;
    if (/"format"\s*:\s*"csv"/i.test(event.input ?? '')) return true;
    const trimmed = event.output.trimStart();
    return event.output.includes(',') && event.output.includes('\n') && !trimmed.startsWith('|');
  }

  function traceBlock(label, text, { csvName } = {}) {
    return h('div', { class: 'trace-block' },
      h('div', { class: 'trace-block-head' },
        h('span', {}, label),
        h('div', { class: 'trace-block-actions' },
          csvName ? h('button', { type: 'button', class: 'trace-copy', onclick: event => { event.stopPropagation(); downloadCsv(text, csvName); } }, icon('fileText', 12), '下载 CSV') : null,
          h('button', { type: 'button', class: 'trace-copy', onclick: event => { event.stopPropagation(); copyText(text, `${label}已复制`); } }, icon('copy', 12), '复制'))),
      h('pre', { class: 'trace-code mono' }, text));
  }

  function renderTraceStep(event) {
    const isModel = event.kind === 'MODEL';
    const isDelegate = !isModel && typeof event.tool === 'string' && event.tool.startsWith('delegate_');
    const tone = statusTone(event.status);
    const hasDetail = Boolean(event.input || event.output || event.totalTokens !== null && event.totalTokens !== undefined || event.truncated);
    const metaParts = [];
    if (event.durationMs !== null && event.durationMs !== undefined) metaParts.push(formatDuration(event.durationMs));
    if (isModel && event.totalTokens !== null && event.totalTokens !== undefined) {
      metaParts.push(`${formatTokens(event.totalTokens)} tok`);
    }
    const header = h('div', { class: 'step-main' },
      h('span', { class: 'step-icon' }, icon(isModel ? 'sparkles' : (isDelegate ? 'agents' : (TRACE_ICON[tone] ?? 'info')), 13)),
      h('div', { class: 'step-info' },
        h('div', { class: 'step-title-row' },
          tag(isModel ? '模型' : (isDelegate ? '专家' : '工具'), (isModel || isDelegate) ? 'info' : 'neutral'),
          h('span', { class: 'step-name mono' }, event.tool)),
        metaParts.length > 0 && h('div', { class: 'step-meta mono' }, metaParts.join(' · '))),
      h('span', { class: 'step-status' }, statusText(event.status)));

    if (!hasDetail) return h('li', { class: 'step', 'data-tone': tone }, header);
    const body = h('div', { class: 'step-body' });
    if (isModel && event.totalTokens !== null && event.totalTokens !== undefined) {
      body.append(h('div', { class: 'trace-usage mono' },
        `Token：输入 ${formatTokens(event.inputTokens)} · 输出 ${formatTokens(event.outputTokens)} · 合计 ${formatTokens(event.totalTokens)}`));
    }
    if (event.input) body.append(traceBlock('输入参数', event.input));
    if (event.output) {
      const csvName = isCsvOutput(event) ? `agenthub-table-${SHORT(run.id)}.csv` : null;
      body.append(traceBlock(isModel ? '模型决策' : '返回结果', event.output, { csvName }));
    }
    if (event.truncated) body.append(h('div', { class: 'trace-truncated' }, '内容过长，已按安全上限截断'));
    return h('li', { class: 'step step-expandable', 'data-tone': tone },
      h('details', {}, h('summary', { class: 'step-summary' }, header), body));
  }

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/runs' }, icon('chevronLeft'), '运行记录'),
    h('div', { class: 'detail-title-row' },
      h('div', {}, status, h('h2', { class: 'detail-title' }, run.task)),
      detailActions),
    meta,
    h('div', { class: 'run-layout' },
      h('div', { class: 'stack' },
        h('section', { class: 'card' }, h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '输出')), output),
        childSection),
      h('aside', { class: 'card' }, h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '执行轨迹', traceCount)), trace))));
  paint(run);

  let alive = true;
  let source = null;
  let polling = false;
  const seenTraceKeys = new Set(run.trace.map(ev => `${ev.kind ?? 'TOOL'}|${ev.callId ?? ''}|${ev.createdAt ?? ''}|${ev.tool}`));

  async function fallbackPoll() {
    if (polling) return;
    polling = true;
    while (alive && isActive(run.status)) {
      await sleep(1500);
      if (!alive) return;
      try {
        run = await api('/runs/' + encodeURIComponent(id));
        paint(run);
      } catch (failure) {
        toast(failure.message, 'error');
        return;
      }
    }
    if (alive) ctx.load().catch(() => {});
  }

  if (isActive(run.status) && typeof EventSource !== 'undefined') {
    source = new EventSource('/api/runs/' + encodeURIComponent(id) + '/stream');
    source.addEventListener('snapshot', event => {
      if (!alive) return;
      run = JSON.parse(event.data);
      seenTraceKeys.clear();
      for (const ev of run.trace ?? []) seenTraceKeys.add(`${ev.kind ?? 'TOOL'}|${ev.callId ?? ''}|${ev.createdAt ?? ''}|${ev.tool}`);
      paint(run);
    });
    source.addEventListener('status', event => {
      if (!alive) return;
      const data = JSON.parse(event.data);
      run = { ...run, status: data.status };
      paint(run);
    });
    source.addEventListener('trace', event => {
      if (!alive) return;
      const ev = JSON.parse(event.data);
      const key = `${ev.kind ?? 'TOOL'}|${ev.callId ?? ''}|${ev.createdAt ?? ''}|${ev.tool}`;
      if (!seenTraceKeys.has(key)) {
        seenTraceKeys.add(key);
        run = { ...run, trace: [...(run.trace ?? []), ev] };
        paint(run);
      }
    });
    source.addEventListener('delta', event => {
      if (!alive) return;
      const data = JSON.parse(event.data);
      if (data.replyId && data.replyId !== streamReplyId) {
        streamReplyId = data.replyId;
        streamBuffer = '';
      }
      streamBuffer += data.text ?? '';
      paint(run);
    });
    source.addEventListener('done', event => {
      if (!alive) return;
      run = JSON.parse(event.data);
      streamBuffer = '';
      paint(run);
      source?.close();
      source = null;
      ctx.load().catch(() => {});
    });
    source.onerror = () => {
      source?.close();
      source = null;
      if (alive && isActive(run.status)) fallbackPoll();
    };
  } else if (isActive(run.status)) {
    fallbackPoll();
  }
  return () => {
    alive = false;
    source?.close();
    source = null;
  };
}
