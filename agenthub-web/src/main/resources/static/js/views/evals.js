/* 评测：回归集管理、一键回放（支持技能草稿）、断言报告与基线对比。 */
import { api } from '../api.js';
import {
  h, icon, badge, tag, relativeTime, absoluteTime, formatDuration, formatTokens,
  drawer, confirmDialog, field, input, select, textarea, empty, notFound, alert, toast,
} from '../ui.js';

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const splitList = text => String(text ?? '').split(/[\n,，]/).map(s => s.trim()).filter(Boolean);
const joinList = list => (list ?? []).join(', ');

function parseNum(value) {
  const trimmed = String(value ?? '').trim();
  if (!trimmed) return null;
  const num = Number(trimmed);
  return Number.isFinite(num) && num >= 0 ? Math.round(num) : null;
}

export async function openCaseFromRunDrawer(ctx, run) {
  const suites = await api('/evals');
  const agent = run.spec?.agent;
  const tools = [...new Set((run.trace ?? [])
    .filter(ev => (ev.kind ?? 'TOOL') === 'TOOL' && ev.tool && ev.tool !== 'load_skill_through_path')
    .map(ev => ev.tool))];
  const targetSuite = select('suiteId', [
    ['__new__', '新建评测集'],
    ...suites.map(s => [s.id, `${s.name}（${s.cases.length} 条）`]),
  ], suites[0]?.id ?? '__new__');
  const suiteName = input('suiteName', { placeholder: '如：生产报表回归集', required: false, maxlength: 100 });
  const caseName = input('caseName', { value: run.task.slice(0, 40), maxlength: 120 });
  const mustTools = input('mustCallTools', { value: joinList(tools), required: false, placeholder: '逗号分隔，如 production_by_station, preview_report' });
  const mustContain = input('outputContains', { value: '', required: false, placeholder: '逗号分隔，如 128.50' });
  const suiteNameField = field('新评测集名称', suiteName);
  const suiteSelect = targetSuite.querySelector('select');
  const sync = () => {
    suiteNameField.hidden = suiteSelect.value !== '__new__';
    suiteName.required = suiteSelect.value === '__new__';
  };
  suiteSelect.addEventListener('change', sync);
  sync();

  drawer({
    title: '转为评测用例',
    description: '将本次运行沉淀为可重复回放的回归用例，用于后续改技能或换模型时验收。',
    submitText: '保存用例',
    content: h('div', { class: 'form' },
      field('目标评测集', targetSuite),
      suiteNameField,
      field('用例名称', caseName),
      field('任务输入', textarea('task', run.task, { rows: 3, maxlength: 4000 })),
      field('必须调用的工具', mustTools, { optional: '可选', hint: '已自动填入本次运行中调用过的非内置工具' }),
      field('输出必须包含', mustContain, { optional: '可选', hint: '多个关键词用逗号分隔，全部包含才算通过' })),
    async onSubmit(form) {
      const testCase = {
        name: form.get('caseName').trim(),
        task: form.get('task').trim(),
        assertions: {
          mustCallTools: splitList(form.get('mustCallTools')),
          forbidTools: [],
          outputContains: splitList(form.get('outputContains')),
          outputNotContains: [],
          expectComplete: true,
        },
      };
      const suiteId = form.get('suiteId');
      if (suiteId === '__new__') {
        await api('/evals', {
          method: 'POST',
          body: { name: form.get('suiteName').trim(), description: '', agentId: agent?.id ?? ctx.data.agents[0]?.id, cases: [testCase] },
        });
      } else {
        const existing = suites.find(s => s.id === suiteId);
        await api('/evals/' + encodeURIComponent(suiteId), {
          method: 'PUT',
          body: { name: existing.name, description: existing.description, agentId: existing.agentId, cases: [...existing.cases, testCase] },
        });
      }
      toast('已添加到评测集');
      ctx.navigate('/evals');
    },
  });
}

function openSuiteDrawer(ctx, existing, onSaved) {
  const editing = Boolean(existing);
  const cases = (existing?.cases?.length ? existing.cases : [{
    name: '', task: '',
    assertions: { mustCallTools: [], forbidTools: [], outputContains: [], outputNotContains: [], expectComplete: true, maxDurationMs: null, maxTotalTokens: null },
  }]).map(c => ({ ...c, assertions: { ...(c.assertions ?? {}) } }));

  const nameInput = input('name', { value: existing?.name ?? '', maxlength: 100, placeholder: '如：采油站产量回归集' });
  const descInput = textarea('description', existing?.description ?? '', { rows: 2, maxlength: 500, required: false, placeholder: '简要说明回归目标' });
  const agentSelect = select('agentId', ctx.data.agents.map(a => [a.id, a.name]), existing?.agentId ?? ctx.data.agents[0]?.id);
  const casesHost = h('div', { class: 'eval-cases-editor' });

  function renderCases() {
    casesHost.replaceChildren(...cases.map((item, idx) => {
      const card = h('div', { class: 'card eval-case-card' },
        h('div', { class: 'eval-case-head' },
          h('strong', {}, `用例 ${idx + 1}`),
          cases.length > 1 && h('button', {
            type: 'button', class: 'btn ghost', onclick: () => { cases.splice(idx, 1); renderCases(); },
          }, icon('x', 14), '移除')),
        h('div', { class: 'form' },
          field('用例名称', input(`case_name_${idx}`, { value: item.name ?? '', maxlength: 120, placeholder: '如：ST-001 产量核对', oninput: e => { item.name = e.target.value; } })),
          field('任务', textarea(`case_task_${idx}`, item.task ?? '', { rows: 2, maxlength: 4000, placeholder: '输入发送给智能体的任务', oninput: e => { item.task = e.target.value; } })),
          h('div', { class: 'form-grid' },
            field('必须调用工具', input(`case_must_${idx}`, { value: joinList(item.assertions.mustCallTools), required: false, placeholder: '逗号分隔', oninput: e => { item.assertions.mustCallTools = splitList(e.target.value); } }), { optional: '可选' }),
            field('禁止调用工具', input(`case_forbid_${idx}`, { value: joinList(item.assertions.forbidTools), required: false, placeholder: '逗号分隔', oninput: e => { item.assertions.forbidTools = splitList(e.target.value); } }), { optional: '可选' })),
          h('div', { class: 'form-grid' },
            field('输出须包含', input(`case_inc_${idx}`, { value: joinList(item.assertions.outputContains), required: false, placeholder: '逗号分隔', oninput: e => { item.assertions.outputContains = splitList(e.target.value); } }), { optional: '可选' }),
            field('输出不得包含', input(`case_exc_${idx}`, { value: joinList(item.assertions.outputNotContains), required: false, placeholder: '逗号分隔', oninput: e => { item.assertions.outputNotContains = splitList(e.target.value); } }), { optional: '可选' })),
          h('div', { class: 'form-grid' },
            field('耗时上限 (ms)', input(`case_dur_${idx}`, { value: item.assertions.maxDurationMs ?? '', required: false, type: 'number', placeholder: '不限制', oninput: e => { item.assertions.maxDurationMs = parseNum(e.target.value); } }), { optional: '可选' }),
            field('Token 上限', input(`case_tok_${idx}`, { value: item.assertions.maxTotalTokens ?? '', required: false, type: 'number', placeholder: '不限制', oninput: e => { item.assertions.maxTotalTokens = parseNum(e.target.value); } }), { optional: '可选' }))));
      return card;
    }));
  }
  renderCases();

  drawer({
    title: editing ? '编辑评测集' : '新建评测集',
    description: '每条用例都会真实触发一次 Agent 运行，并用确定性断言判定通过与否。',
    size: 'wide',
    submitText: editing ? '保存修改' : '创建评测集',
    content: h('div', { class: 'form' },
      field('评测集名称', nameInput),
      field('默认智能体', agentSelect),
      field('说明', descInput, { optional: '可选' }),
      h('div', { class: 'eval-section-bar' },
        h('h3', { class: 'section-title', style: { margin: 0 } }, '评测用例'),
        h('button', {
          type: 'button', class: 'btn secondary',
          onclick: () => {
            cases.push({ name: '', task: '', assertions: { mustCallTools: [], forbidTools: [], outputContains: [], outputNotContains: [], expectComplete: true, maxDurationMs: null, maxTotalTokens: null } });
            renderCases();
          },
        }, icon('plus', 14), '添加用例')),
      casesHost),
    async onSubmit(form) {
      const payload = {
        name: form.get('name').trim(),
        description: (form.get('description') ?? '').trim(),
        agentId: form.get('agentId'),
        cases: cases.map(c => ({
          id: c.id ?? null,
          name: (c.name ?? '').trim(),
          task: (c.task ?? '').trim(),
          assertions: {
            mustCallTools: c.assertions.mustCallTools ?? [],
            forbidTools: c.assertions.forbidTools ?? [],
            outputContains: c.assertions.outputContains ?? [],
            outputNotContains: c.assertions.outputNotContains ?? [],
            expectComplete: true,
            maxDurationMs: c.assertions.maxDurationMs ?? null,
            maxTotalTokens: c.assertions.maxTotalTokens ?? null,
          },
        })),
      };
      if (editing) await api('/evals/' + encodeURIComponent(existing.id), { method: 'PUT', body: payload });
      else await api('/evals', { method: 'POST', body: payload });
      toast(editing ? '评测集已更新' : '评测集已创建');
      await onSaved();
    },
  });
}

function openRunEvalDrawer(ctx, suite) {
  drawer({
    title: '运行评测回归',
    description: `将依次执行「${suite.name}」中的 ${suite.cases.length} 条用例。选择草稿试跑时仅开放演示能力。`,
    submitText: '开始回归',
    content: h('div', { class: 'form' },
      field('被测智能体', select('agentId', ctx.data.agents.map(a => [a.id, a.name]), suite.agentId)),
      field('技能草稿（可选）', select('draftName', [
        ['', '使用智能体已绑定的发布版本'],
        ...ctx.data.drafts.map(d => [d.name, `${d.name}（草稿试跑）`]),
      ], '', { required: false }), { optional: '发布前验收' })),
    async onSubmit(form) {
      const run = await api('/evals/' + encodeURIComponent(suite.id) + '/runs', {
        method: 'POST',
        body: { agentId: form.get('agentId'), draftName: form.get('draftName') || null },
      });
      toast('已发起回归评测');
      ctx.navigate('/eval-runs/' + encodeURIComponent(run.id));
    },
  });
}

export async function EvalsList(el, ctx) {
  const canBuild = ctx.can('build');
  if (canBuild) {
    ctx.setActions(h('button', {
      class: 'btn primary',
      onclick: () => openSuiteDrawer(ctx, null, () => ctx.rerender()),
    }, icon('plus'), '新建评测集'));
  }

  const [suites, evalRuns] = await Promise.all([api('/evals'), api('/eval-runs')]);
  const agentName = id => ctx.data.agents.find(a => a.id === id)?.name ?? id;

  const suitesCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '评测集', h('span', { class: 'count' }, suites.length))),
    h('div', { class: 'card-body flush' }, suites.length ? h('div', { class: 'item-list' }, suites.map(suite =>
      h('div', { class: 'item' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, suite.name, tag(`${suite.cases.length} 条用例`, 'neutral')),
          h('div', { class: 'item-desc' }, suite.description || `默认智能体：${agentName(suite.agentId)}`)),
        h('div', { class: 'detail-actions' }, ...(canBuild ? [
          h('button', { class: 'btn primary', onclick: () => openRunEvalDrawer(ctx, suite) }, icon('play', 14), '运行'),
          h('button', { class: 'btn secondary', onclick: () => openSuiteDrawer(ctx, suite, () => ctx.rerender()) }, '编辑'),
          h('button', {
            class: 'btn ghost',
            onclick: async () => {
              const ok = await confirmDialog({ title: '删除评测集', message: `确认删除「${suite.name}」？历史评测报告会保留。`, confirmText: '删除', danger: true });
              if (!ok) return;
              await api('/evals/' + encodeURIComponent(suite.id), { method: 'DELETE' });
              toast('评测集已删除');
              ctx.rerender();
            },
          }, '删除'),
        ] : [h('span', { class: 'muted' }, '只读')])))))
      : empty('evals', '还没有评测集', '可以从历史运行一键转入，或手动新建回归用例集。')));

  const runsCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '最近评测报告', h('span', { class: 'count' }, evalRuns.length))),
    h('div', { class: 'card-body flush' }, evalRuns.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
        h('thead', {}, h('tr', {}, h('th', {}, '评测集'), h('th', {}, '智能体 / 技能'), h('th', {}, '状态'), h('th', {}, '通过率'), h('th', {}, '耗时'), h('th', {}, 'Token'), h('th', {}, '时间'))),
        h('tbody', {}, evalRuns.map(run => h('tr', {},
          h('td', {}, h('a', { class: 'cell-main truncate', href: '#/eval-runs/' + encodeURIComponent(run.id) }, run.suiteName)),
          h('td', {}, `${run.agentName ?? run.agentId} · ${run.draftName ? `${run.draftName}（草稿）` : (run.skillName ?? '—')}`),
          h('td', {}, badge(run.status)),
          h('td', {}, h('span', { class: 'mono' }, `${run.passCount} / ${run.totalCases}`)),
          h('td', {}, h('span', { class: 'muted mono' }, formatDuration(run.totalDurationMs))),
          h('td', {}, h('span', { class: 'muted mono' }, formatTokens(run.totalTokens))),
          h('td', {}, h('span', { class: 'cell-time', title: absoluteTime(run.createdAt) }, relativeTime(run.createdAt))))))))
      : empty('runs', '还没有评测记录', '点击评测集右侧的「运行」即可开始回归测试。')));

  el.append(h('div', { class: 'stack' }, suitesCard, runsCard));
}

export async function EvalRunDetail(el, ctx, [id]) {
  let detail;
  try { detail = await api('/eval-runs/' + encodeURIComponent(id)); }
  catch { el.append(notFound('这条评测报告', '#/evals', '评测')); return; }

  const statusWrap = h('span');
  const meta = h('dl', { class: 'meta' });
  const compareHost = h('div');
  const theadRow = h('tr');
  const tbody = h('tbody');
  const headerTitle = h('h2', { class: 'detail-title' });
  let comparison = null;

  const peerRuns = (await api('/eval-runs?suiteId=' + encodeURIComponent(detail.run.suiteId)))
    .filter(r => r.id !== id && r.status === 'COMPLETED');
  const compareWrap = h('div', { class: 'detail-actions' });
  if (peerRuns.length) {
    const pick = select('baseId', [['', '选择基线对比…'], ...peerRuns.map(r => [r.id, `${absoluteTime(r.createdAt)} · ${r.passCount}/${r.totalCases} · ${r.draftName ? '草稿' : (r.model ?? '—')}`])], '', { required: false });
    pick.querySelector('select').addEventListener('change', async e => {
      const baseId = e.target.value;
      if (!baseId) {
        comparison = null;
        compareHost.replaceChildren();
        paint(detail);
        return;
      }
      try {
        comparison = await api(`/eval-runs/${encodeURIComponent(id)}/compare?baseId=${encodeURIComponent(baseId)}`);
        compareHost.replaceChildren(alert(comparison.regressed > 0 ? 'err' : 'info',
          `对比基线：通过数变化 ${comparison.passDelta >= 0 ? '+' : ''}${comparison.passDelta}，回归 ${comparison.regressed} 条，修复 ${comparison.fixed} 条。`));
        paint(detail);
      } catch (failure) { toast(failure.message, 'error'); }
    });
    compareWrap.append(pick);
  }

  function formatDelta(value, unit) {
    if (value === null || value === undefined || value === 0) return null;
    return `${value > 0 ? '+' : ''}${value}${unit}`;
  }

  function paint(current) {
    const run = current.run;
    ctx.setTitle('评测报告', run.suiteName);
    statusWrap.replaceChildren(badge(run.status));
    headerTitle.textContent = run.suiteName;
    const rate = run.totalCases ? `${Math.round((run.passCount / run.totalCases) * 100)}%` : '—';
    meta.replaceChildren(
      h('div', {}, h('dt', {}, '智能体'), h('dd', {}, h('a', { href: '#/agents/' + encodeURIComponent(run.agentId) }, run.agentName ?? run.agentId))),
      h('div', {}, h('dt', {}, '技能'), h('dd', {}, run.draftName ? `${run.draftName}（草稿试跑）` : (run.skillName ?? '—'))),
      h('div', {}, h('dt', {}, '模型'), h('dd', {}, run.model ?? '—')),
      h('div', {}, h('dt', {}, '通过率'), h('dd', { class: 'mono' }, `${run.passCount} / ${run.totalCases}（${rate}）`)),
      h('div', {}, h('dt', {}, '总耗时'), h('dd', { class: 'mono' }, formatDuration(run.totalDurationMs))),
      h('div', {}, h('dt', {}, '总 Token'), h('dd', { class: 'mono' }, formatTokens(run.totalTokens))));

    const diffByCase = new Map((comparison?.cases ?? []).map(c => [c.caseId, c]));
    theadRow.replaceChildren(
      h('th', {}, '用例'), h('th', {}, '结果'),
      ...(comparison ? [h('th', {}, '基线对比')] : []),
      h('th', {}, '断言明细'), h('th', {}, '耗时'), h('th', {}, 'Token'), h('th', {}, '轨迹'));

    tbody.replaceChildren(...current.results.map(item => {
      const diff = diffByCase.get(item.caseId);
      const deltas = diff ? [formatDelta(diff.durationDeltaMs, ' ms'), formatDelta(diff.tokenDelta, ' tok')].filter(Boolean) : [];
      return h('tr', {},
        h('td', {}, h('div', { class: 'cell-main' }, item.caseName), h('div', { class: 'muted', style: { fontSize: '12px' } }, item.task)),
        h('td', {}, item.passed === null ? badge(item.status) : tag(item.passed ? '通过' : '失败', item.passed ? 'ok' : 'err')),
        ...(comparison ? [h('td', {}, diff ? h('div', { style: { display: 'grid', gap: '3px' } },
          badge(diff.change),
          deltas.length > 0 && h('span', { class: 'muted mono', style: { fontSize: '11.5px' } }, deltas.join(' · '))) : h('span', { class: 'muted' }, '—'))] : []),
        h('td', {}, item.failures?.length ? h('ul', { class: 'eval-failures' }, item.failures.map(f => h('li', {}, f))) : h('span', { class: 'muted' }, '—')),
        h('td', {}, h('span', { class: 'muted mono' }, formatDuration(item.durationMs))),
        h('td', {}, h('span', { class: 'muted mono' }, formatTokens(item.totalTokens))),
        h('td', {}, item.runId ? h('a', { class: 'btn secondary', href: '#/runs/' + encodeURIComponent(item.runId) }, '查看 Trace') : h('span', { class: 'muted' }, '—')));
    }));
  }

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/evals' }, icon('chevronLeft'), '评测'),
    h('div', { class: 'detail-title-row' }, h('div', {}, statusWrap, headerTitle), compareWrap),
    meta,
    compareHost,
    h('section', { class: 'card' },
      h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '用例明细')),
      h('div', { class: 'card-body flush' }, h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
        h('thead', {}, theadRow),
        tbody))))));
  paint(detail);

  let alive = true;
  (async () => {
    while (alive && ['QUEUED', 'RUNNING'].includes(detail.run.status)) {
      await sleep(1200);
      if (!alive) return;
      try { detail = await api('/eval-runs/' + encodeURIComponent(id)); paint(detail); }
      catch (failure) { toast(failure.message, 'error'); return; }
    }
  })();
  return () => { alive = false; };
}
