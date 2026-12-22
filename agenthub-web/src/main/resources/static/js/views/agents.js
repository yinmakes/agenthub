/* 智能体：列表、详情与新建、编辑抽屉。 */
import { api } from '../api.js';
import {
  h, icon, tag, kindTag, visibilityTag, relativeTime, absoluteTime, badge, drawer, confirmDialog, field, select, input, textarea, empty, notFound, alert, copyText, toast,
} from '../ui.js';

const GRANT_KEY = 'agenthub.agent.grants';
const BUILTIN_KEY = 'agenthub.agent.builtinTools';
const KIND_GROUP = { JDBC: '数据库', HTTP: 'HTTP 接口', MCP: 'MCP 工具' };

function versionTag(releaseId, releaseName) {
  if (!releaseId) return '';
  if (releaseName && releaseId.startsWith(releaseName + '-')) {
    return releaseId.slice(releaseName.length + 1);
  }
  return releaseId.slice(0, 8);
}

function readGrants() {
  try { return JSON.parse(localStorage.getItem(GRANT_KEY) || 'null'); } catch { return null; }
}
function readBuiltin() {
  try { return JSON.parse(localStorage.getItem(BUILTIN_KEY) || 'null'); } catch { return null; }
}

function wouldCreateCycle(allAgents, parentId, candidateId) {
  if (!parentId || !candidateId) return false;
  if (parentId === candidateId) return true;
  const map = new Map(allAgents.map(a => [a.id, a.subAgentIds ?? []]));
  const stack = [candidateId];
  const seen = new Set();
  while (stack.length) {
    const current = stack.pop();
    if (current === parentId) return true;
    if (seen.has(current)) continue;
    seen.add(current);
    for (const next of (map.get(current) ?? [])) stack.push(next);
  }
  return false;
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
    release.name, `${versionTag(release.id, release.name)} · ${relativeTime(release.publishedAt)}`, `技能 ${release.name}`)));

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

  const builtinCatalog = data.builtinTools ?? [];
  const savedBuiltin = editing ? null : readBuiltin();
  const rememberedBuiltin = new Set(editing
    ? (agent.builtinTools ?? [])
    : (Array.isArray(savedBuiltin) ? savedBuiltin : [])
      .filter(id => builtinCatalog.some(group => group.id === id)));

  const builtinList = h('div', { class: 'builtin-list' }, builtinCatalog.map(item => h('label', { class: 'builtin-option' },
    h('input', { type: 'checkbox', name: 'builtinTools', value: item.id, checked: rememberedBuiltin.has(item.id) }),
    h('div', { class: 'builtin-body' },
      h('div', { class: 'builtin-title' }, item.name),
      h('div', { class: 'builtin-desc' }, item.description),
      h('div', { class: 'builtin-tools mono' }, item.toolNames.map(name => h('span', { class: 'builtin-chip' }, name)))))));

  builtinList.addEventListener('change', () => {
    if (!editing) {
      const selected = [...builtinList.querySelectorAll('input[name="builtinTools"]:checked')].map(box => box.value);
      try { localStorage.setItem(BUILTIN_KEY, JSON.stringify(selected)); } catch { /* 隐私模式下仅本次生效 */ }
    }
  });

  const profiles = data.modelProfiles ?? [];
  const defaultModelLabel = data.modelLabel || data.model || data.mode || '默认模型';
  const currentModelId = editing ? (agent.modelProfileId ?? '') : '';
  const modelOptions = [
    ['', `跟随全局默认（当前：${defaultModelLabel}）`],
    ...profiles.map(p => [p.id, `${p.name}（${p.modelName}）`]),
    ['__demo__', '离线演示模型'],
  ];
  if (currentModelId && !modelOptions.some(([value]) => value === currentModelId)) {
    modelOptions.push([currentModelId, `${currentModelId}（已失效）`]);
  }
  const modelField = field('使用模型', select('modelProfileId', modelOptions, currentModelId, { required: false }), {
    optional: '可选',
    hint: '默认跟随左下角全局模型；也可单独指定已保存的大模型。',
  });

  const selectedSubAgents = new Set(editing ? (agent.subAgentIds ?? []) : []);
  const candidateAgents = data.agents.filter(item => !editing || item.id !== agent.id);
  const subAgentList = candidateAgents.length
    ? h('div', { class: 'subagent-picker' }, candidateAgents.map(item => {
      const cyclic = editing && wouldCreateCycle(data.agents, agent.id, item.id);
      const itemModel = modelInfo(data, item.modelProfileId);
      const itemDesc = item.description || item.instructions || '';
      const capCount = (item.capabilityIds?.length ?? 0) + (item.builtinTools?.length ?? 0);
      return h('label', { class: 'subagent-option', 'data-disabled': cyclic ? 'true' : 'false' },
        h('input', {
          type: 'checkbox',
          name: 'subAgentIds',
          value: item.id,
          checked: !cyclic && selectedSubAgents.has(item.id),
          disabled: cyclic,
        }),
        h('div', { class: 'subagent-body' },
          h('div', { class: 'subagent-title' },
            h('strong', {}, item.name),
            tag(itemModel.label, itemModel.tone),
            capCount ? tag(`${capCount} 项工具`, 'neutral') : null,
            cyclic ? tag('将形成环路', 'warn') : null),
          h('div', { class: 'subagent-desc truncate', title: itemDesc }, itemDesc)));
    }))
    : h('div', { class: 'field-hint' }, '暂无其他可委派的智能体，先创建领域专家后即可挂载到总控下。');

  const authEnabled = ctx.authEnabled();
  const initialVis = editing ? (agent.visibility || 'SHARED') : (authEnabled ? 'PRIVATE' : 'SHARED');
  const visWrap = select('visibility', [
    ['PRIVATE', '私有（仅自己与管理员可见）'],
    ['SHARED', '团队共享（所有成员可用）'],
    ['RESTRICTED', '指定授权（按角色或成员开放）'],
  ], initialVis, { required: false });
  const visSelect = visWrap.querySelector('select');
  const selectedRoles = new Set(editing ? (agent.allowedRoles ?? []) : []);
  const selectedUsers = new Set(editing ? (agent.allowedUserIds ?? []) : []);
  const roleChecks = [['BUILDER', '构建者（BUILDER）'], ['VIEWER', '使用者（VIEWER）']].map(([role, label]) =>
    h('label', { class: 'check' },
      h('input', { type: 'checkbox', name: 'allowedRoles', value: role, checked: selectedRoles.has(role) }),
      h('span', { class: 'check-id' }, role),
      h('span', { class: 'check-desc' }, label)));
  const directoryUsers = (data.users ?? []).filter(u => u.role !== 'ADMIN' && u.id !== ctx.user()?.id);
  const userChecks = directoryUsers.map(u =>
    h('label', { class: 'check' },
      h('input', { type: 'checkbox', name: 'allowedUserIds', value: u.id, checked: selectedUsers.has(u.id) }),
      h('span', { class: 'check-id' }, u.displayName || u.username),
      h('span', { class: 'check-desc mono' }, `${u.username} · ${u.role}`)));
  const grantAccessBox = h('div', { class: 'check-list grant-groups', hidden: initialVis !== 'RESTRICTED', style: { marginTop: '8px' } },
    h('section', { class: 'check-group' }, h('h3', { class: 'check-group-title' }, '授权角色'), roleChecks),
    userChecks.length
      ? h('section', { class: 'check-group' }, h('h3', { class: 'check-group-title' }, '授权成员'), userChecks)
      : h('div', { class: 'grant-count' }, '暂无可单独授权的其他非管理员成员。'));
  visSelect.addEventListener('change', () => {
    grantAccessBox.hidden = visSelect.value !== 'RESTRICTED';
  });

  const sandboxStatus = data.sandbox ?? { dockerEnabled: false };
  const serverDockerReady = Boolean(sandboxStatus.dockerEnabled);
  const sandboxChecked = editing && Boolean(agent.sandboxEnabled);
  const sandboxDisabled = !serverDockerReady && !sandboxChecked;
  const sandboxSpecText = serverDockerReady
    ? `镜像：${sandboxStatus.image || 'python:3.12-slim'} · 网络：${sandboxStatus.network || 'none'} · 内存：${sandboxStatus.memoryMb ?? 512} MiB · CPU：${sandboxStatus.cpus ?? 1} 核`
    : '服务端尚未启用 Docker 沙箱（启动参数加 --agenthub.sandbox.docker.enabled=true 或设置环境变量 AGENTHUB_DOCKER_SANDBOX_ENABLED=true 并确保 Docker Daemon 可用）。';
  const sandboxSection = h('div', { class: 'form-section' },
    h('h3', { class: 'section-title' }, '代码执行沙箱（Docker）'),
    h('label', { class: 'builtin-option', style: sandboxDisabled ? { opacity: '.65', cursor: 'not-allowed' } : null },
      h('input', {
        type: 'checkbox',
        name: 'sandboxEnabled',
        value: 'true',
        checked: sandboxChecked,
        disabled: sandboxDisabled,
      }),
      h('div', { class: 'builtin-body' },
        h('div', { class: 'builtin-title' }, '允许在隔离 Docker 容器中执行技能脚本',
          ' ',
          tag(serverDockerReady ? '服务端已就绪' : '服务端未启用', serverDockerReady ? 'ok' : 'neutral')),
        h('div', { class: 'builtin-desc' }, '开启后，AgentScope 会将技能包投影至临时隔离容器并开放沙箱内 execute 工具，用于运行 scripts/*.py 等脚本。默认禁用网络且限制资源。'),
        h('div', { class: 'field-hint', style: { marginTop: '4px' } }, sandboxSpecText))));

  drawer({
    title: editing ? '编辑智能体' : '新建智能体',
    description: editing
      ? '修改对之后发起的运行生效；已完成的运行保留当时的配置快照。'
      : '智能体由系统指令、一个技能版本、模型选择、外部能力授权、内置基础工具与可选的子智能体组成。',
    submitText: editing ? '保存' : '创建',
    size: 'wide',
    content: h('div', { class: 'form-stack' },
      h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '基本信息'),
        h('div', { class: 'form-grid' },
          field('名称', input('name', { value: agent?.name ?? '', placeholder: '综合运营总控助手', maxlength: 80 })),
          modelField),
        field('职责说明', input('description', {
          value: agent?.description ?? '',
          required: false,
          maxlength: 300,
          placeholder: '一句话说明这位专家擅长什么，供总控智能体路由决策',
        }), { optional: '可选', hint: '留空时自动截取系统指令前 120 字作为路由描述。' }),
        field('系统指令', textarea('instructions', agent?.instructions ?? '', { rows: 4, maxlength: 4000, placeholder: '描述智能体的角色、回答范围和约束' }))),
      authEnabled ? h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '可见性与使用授权'),
        field('可见范围', visWrap, { hint: '私有仅归属人与管理员可用；指定授权可按角色或成员精准开放对话与运行权限。' }),
        grantAccessBox) : null,
      h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '可委派领域专家（子智能体）'),
        h('p', { class: 'field-hint', style: { marginTop: '-6px' } }, '勾选后，本智能体将作为总控，按业务问题实时调度所选专家协同完成任务。每位专家独立使用其自身绑定的模型、技能与权限。'),
        subAgentList),
      sandboxSection,
      builtinCatalog.length ? h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '内置基础工具'),
        h('p', { class: 'field-hint', style: { marginTop: '-6px' } }, '平台自带的纯计算与格式化工具，不连接外部系统，草稿试跑同样可用。'),
        builtinList) : null,
      h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '技能与能力授权'),
        h('div', { class: 'grant-picker' }, filter, groups,
          data.capabilities.length ? null : h('div', { class: 'grant-count' }, '还没有登记能力，可先在能力接入中登记。'), count),
        h('p', { class: 'field-hint' }, '技能版本单选，能力可多选；数据库类能力最多绑定一个，技能包含查询定义时必须绑定数据源。'))),
    onSubmit: async form => {
      const vis = authEnabled ? (form.get('visibility') || initialVis) : undefined;
      const payload = {
        name: form.get('name'),
        description: (form.get('description') ?? '').trim(),
        instructions: form.get('instructions'),
        releaseId: form.get('releaseId'),
        capabilityIds: form.getAll('capabilityIds'),
        builtinTools: form.getAll('builtinTools'),
        subAgentIds: form.getAll('subAgentIds'),
        modelProfileId: form.get('modelProfileId') ?? '',
        sandboxEnabled: Boolean(form.get('sandboxEnabled')),
        ...(authEnabled ? {
          visibility: vis,
          allowedRoles: vis === 'RESTRICTED' ? form.getAll('allowedRoles') : [],
          allowedUserIds: vis === 'RESTRICTED' ? form.getAll('allowedUserIds') : [],
        } : {}),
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

function modelInfo(data, modelProfileId) {
  const globalName = data.modelLabel || data.model || data.mode || '默认模型';
  if (!modelProfileId) {
    return { label: '全局默认', sub: globalName, detail: `跟随全局默认（当前：${globalName}）`, tone: 'neutral', custom: false };
  }
  if (modelProfileId === '__demo__') {
    return { label: '离线演示', sub: 'DEMO', detail: '离线演示模型（DEMO）', tone: 'warn', custom: true };
  }
  const profile = (data.modelProfiles ?? []).find(item => item.id === modelProfileId);
  if (profile) {
    const protocol = profile.mode === 'OPENAI' ? 'OpenAI 兼容' : 'DashScope';
    return { label: profile.name, sub: profile.modelName, detail: `${protocol} · ${profile.modelName}`, tone: 'info', custom: true };
  }
  return { label: '已失效', sub: modelProfileId.slice(0, 8), detail: `模型配置已移除（${modelProfileId}）`, tone: 'err', custom: true };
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
    const table = h('table', { class: 'table agent-table' },
      h('colgroup', {},
        h('col', { style: { width: '30%' } }),
        h('col', { style: { width: '19%' } }),
        h('col', { style: { width: '15%' } }),
        h('col', { style: { width: '18%' } }),
        h('col', { style: { width: '180px' } })),
      h('thead', {}, h('tr', {},
        h('th', {}, '名称'),
        h('th', {}, '技能版本'),
        h('th', {}, '模型'),
        h('th', {}, '能力'),
        h('th', { class: 'cell-actions' }, '操作'))),
      h('tbody', {}, list.map(agent => {
        const skillName = releaseName(data, agent.releaseId);
        const version = versionTag(agent.releaseId, skillName);
        const model = modelInfo(data, agent.modelProfileId);
        return h('tr', {},
          h('td', {},
            h('div', { class: 'item-title' },
              h('a', { class: 'cell-main truncate', href: '#/agents/' + agent.id }, agent.name),
              ctx.authEnabled() ? visibilityTag(agent.visibility) : null),
            h('div', { class: 'cell-sub truncate', title: agent.description || agent.instructions },
              (ctx.authEnabled() ? `${ctx.ownerLabel(agent.ownerId)} · ` : '') + (agent.description || agent.instructions))),
          h('td', { class: 'cell-nowrap' },
            h('div', { class: 'mono cell-skill truncate', title: skillName }, skillName),
            h('div', { class: 'cell-sub mono', title: agent.releaseId }, version)),
          h('td', { class: 'cell-nowrap' },
            h('span', { class: 'badge', 'data-tone': model.tone, title: model.detail }, model.label),
            model.sub && h('div', { class: 'cell-sub truncate mono', title: model.detail }, model.sub)),
          h('td', {}, (agent.capabilityIds.length || agent.builtinTools?.length || agent.subAgentIds?.length || agent.sandboxEnabled)
            ? h('div', { class: 'cap-tags' }, [
              ...agent.capabilityIds.map(id => {
                const capability = data.capabilities.find(item => item.id === id);
                return capability ? kindTag(capability.kind) : tag(id, 'neutral');
              }),
              agent.builtinTools?.length ? tag(`内置 ×${agent.builtinTools.length}`, 'accent') : null,
              agent.subAgentIds?.length ? tag(`专家 ×${agent.subAgentIds.length}`, 'info') : null,
              agent.sandboxEnabled ? tag('Docker 沙箱', 'warn') : null,
            ])
            : h('span', { class: 'muted' }, '未绑定')),
          h('td', { class: 'cell-actions' }, h('button', {
            class: 'btn sm secondary', onclick: () => ctx.openRunDrawer({ agentId: agent.id }),
          }, icon('play', 13), '运行'),
          ctx.canManage(agent) && h('button', { class: 'btn sm secondary', onclick: () => openEditor(ctx, agent) }, '编辑'),
          ctx.canManage(agent) && h('button', { class: 'btn sm ghost', onclick: () => remove(ctx, agent, () => ctx.rerender()) }, '删除')));
      })));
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
  const canManage = ctx.canManage(agent);
  ctx.setActions(
    h('button', { class: 'btn primary', onclick: () => ctx.openRunDrawer({ agentId: agent.id }) }, icon('play'), '运行'),
    h('button', { class: 'btn secondary', onclick: () => copyText(agent.id, '已复制智能体调用 ID') }, icon('copy', 14), '复制调用 ID'),
    h('a', { class: 'btn ghost', href: '#/api-keys' }, icon('key', 14), 'API 接入'),
    ...(canManage ? [
      h('button', { class: 'btn secondary', onclick: () => openEditor(ctx, agent) }, '编辑'),
      h('button', { class: 'btn ghost', onclick: () => remove(ctx, agent, () => ctx.navigate('/agents')) }, '删除'),
    ] : []));

  const release = data.releases.find(item => item.id === agent.releaseId);
  const runs = data.runs.filter(run => run.agentId === agent.id).slice(0, 8);
  const capabilities = agent.capabilityIds.map(capabilityId => data.capabilities.find(item => item.id === capabilityId) ?? { id: capabilityId, kind: 'HTTP', description: '', source: 'unknown' });

  const totalRuns = data.runs.filter(run => run.agentId === agent.id).length;

  const instructionCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '职责与系统指令')),
    h('div', { class: 'card-body' },
      agent.description ? h('p', { class: 'item-desc', style: { marginBottom: '10px' } },
        tag('路由职责', 'info'), ' ', agent.description) : null,
      h('p', { class: 'detail-desc' }, agent.instructions)));

  const runsCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '最近运行', h('span', { class: 'count' }, `${totalRuns} 次`))),
    h('div', { class: 'card-body flush' }, runs.length
      ? h('div', { class: 'item-list' }, runs.map(run => h('a', { class: 'item', href: '#/runs/' + run.id },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title truncate', title: run.task }, run.task),
          h('div', { class: 'item-desc' }, relativeTime(run.createdAt))),
        badge(run.status))))
      : h('div', { class: 'trace-empty' }, '还没有运行记录')));

  const releaseCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '技能版本')),
    h('div', { class: 'card-body' }, release
      ? h('div', {},
        h('div', { class: 'item-title' },
          h('a', { class: 'mono', href: '#/skills/' + encodeURIComponent(release.name) }, release.name),
          tag(versionTag(release.id, release.name), 'neutral')),
        h('div', { class: 'item-desc mono', style: { marginTop: '6px' } }, release.id),
        h('div', { class: 'item-desc' }, '发布于 ', absoluteTime(release.publishedAt)),
        release.description && h('p', { class: 'item-desc', style: { marginTop: '10px' } }, release.description))
      : h('span', { class: 'muted' }, '版本不存在或已删除')));

  const subAgents = (agent.subAgentIds ?? []).map(subId => data.agents.find(item => item.id === subId)
    ?? { id: subId, name: subId, description: '智能体已删除或不可用', modelProfileId: '' });

  const subAgentsCard = subAgents.length
    ? h('section', { class: 'card' },
      h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '可委派领域专家', h('span', { class: 'count' }, `${subAgents.length} 位`))),
      h('div', { class: 'card-body flush' }, h('div', { class: 'item-list' }, subAgents.map(sub => {
        const subModel = modelInfo(data, sub.modelProfileId);
        return h('a', { class: 'item', href: '#/agents/' + encodeURIComponent(sub.id) },
          h('div', { class: 'item-body' },
            h('div', { class: 'item-title' }, h('span', {}, sub.name), tag(subModel.label, subModel.tone)),
            h('div', { class: 'item-desc truncate', title: sub.description || sub.instructions || '' }, sub.description || sub.instructions || '无描述')),
          icon('chevronRight', 14));
      }))))
    : null;

  const capabilityCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '允许调用的能力', h('span', { class: 'count' }, `${capabilities.length} 个`))),
    h('div', { class: 'card-body flush' }, capabilities.length
      ? h('div', { class: 'item-list' }, capabilities.map(capability => h('div', { class: 'item' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, kindTag(capability.kind), h('span', { class: 'mono' }, capability.id)),
          h('div', { class: 'item-desc' }, capability.description || '无描述')))))
      : (subAgents.length
        ? h('div', { class: 'trace-empty' }, '该总控未直接绑定外部能力，通过委派领域专家完成任务。')
        : alert('warn', '没有绑定能力，智能体只能依靠模型自身回答。'))));

  const enabledBuiltin = (agent.builtinTools ?? []).map(groupId =>
    (data.builtinTools ?? []).find(item => item.id === groupId)
      ?? { id: groupId, name: groupId, description: '', toolNames: [] });

  const builtinCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '内置基础工具', h('span', { class: 'count' }, `${enabledBuiltin.length} 组`))),
    h('div', { class: 'card-body flush' }, enabledBuiltin.length
      ? h('div', { class: 'item-list' }, enabledBuiltin.map(group => h('div', { class: 'item' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, tag(group.name, 'accent'), group.description && h('span', { class: 'muted', style: { fontSize: '12px', fontWeight: '400' } }, group.description)),
          group.toolNames.length ? h('div', { class: 'builtin-tools mono', style: { marginTop: '6px' } },
            group.toolNames.map(name => h('span', { class: 'builtin-chip' }, name))) : null))))
      : h('div', { class: 'trace-empty' }, '未启用内置基础工具')));

  const model = modelInfo(data, agent.modelProfileId);
  const modelCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '使用模型')),
    h('div', { class: 'card-body' },
      h('div', { class: 'item-title' },
        tag(model.label, model.tone)),
      h('div', { class: 'item-desc mono', style: { marginTop: '6px' } }, model.detail)));

  const accessCard = ctx.authEnabled()
    ? h('section', { class: 'card' },
      h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '访问权限')),
      h('div', { class: 'card-body' },
        h('div', { class: 'item-title' },
          visibilityTag(agent.visibility),
          h('span', { class: 'muted', style: { fontSize: '12px' } }, `归属：${ctx.ownerLabel(agent.ownerId)}`)),
        agent.visibility === 'RESTRICTED'
          ? h('div', { class: 'item-desc', style: { marginTop: '8px' } },
            (agent.allowedRoles?.length ? `授权角色：${agent.allowedRoles.join('、')}` : ''),
            (agent.allowedRoles?.length && agent.allowedUserIds?.length ? ' · ' : ''),
            (agent.allowedUserIds?.length
              ? `授权成员：${agent.allowedUserIds.map(uid => ctx.ownerLabel(uid)).join('、')}`
              : ''),
            (!agent.allowedRoles?.length && !agent.allowedUserIds?.length ? '暂未指定其他授权角色或成员，仅归属人与管理员可用。' : ''))
          : null))
    : null;

  const sandboxStatus = data.sandbox ?? { dockerEnabled: false };
  const sandboxCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' }, h('div', { class: 'card-title' }, '代码执行沙箱')),
    h('div', { class: 'card-body' },
      h('div', { class: 'item-title' },
        agent.sandboxEnabled
          ? tag('已启用（Docker 隔离容器）', sandboxStatus.dockerEnabled ? 'ok' : 'warn')
          : tag('未启用', 'neutral')),
      agent.sandboxEnabled
        ? h('div', { class: 'item-desc mono', style: { marginTop: '6px' } },
          sandboxStatus.dockerEnabled
            ? `${sandboxStatus.image} · network=${sandboxStatus.network} · ${sandboxStatus.memoryMb} MiB · ${sandboxStatus.cpus} CPU`
            : '当前服务端未开启 agenthub.sandbox.docker.enabled，执行前请先启用 Docker 沙箱')
        : h('div', { class: 'item-desc', style: { marginTop: '6px' } },
          '仅允许调用已授权工具与读取技能文档，不可执行技能包内的 Python/Shell 脚本。')));

  el.append(h('div', { class: 'detail' },
    h('a', { class: 'back', href: '#/agents' }, icon('chevronLeft'), '智能体'),
    h('div', { class: 'detail-title-row' },
      h('div', { class: 'item-title' },
        h('h2', { class: 'detail-title' }, agent.name),
        ctx.authEnabled() ? visibilityTag(agent.visibility) : null)),
    h('div', { class: 'grid-2' },
      h('div', { class: 'stack' }, instructionCard, subAgentsCard, runsCard),
      h('div', { class: 'stack' }, accessCard, modelCard, releaseCard, sandboxCard, builtinCard, capabilityCard))));
}
