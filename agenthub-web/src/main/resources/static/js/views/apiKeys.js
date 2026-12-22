/* API 接入：开放 API Key 管理与智能体调用示例。 */
import { api } from '../api.js';
import {
  h, icon, tag, relativeTime, absoluteTime, drawer, confirmDialog, field, input, select, empty, alert, copyText, toast,
} from '../ui.js';

function showSecretDrawer(created) {
  const secret = created.secretKey;
  const box = h('pre', { class: 'code mono', style: { minHeight: 'auto', padding: '12px', userSelect: 'all', whiteSpace: 'break-spaces', wordBreak: 'break-all' } }, secret);
  drawer({
    title: 'API Key 已创建',
    description: `名称：${created.key.name}`,
    content: h('div', { class: 'form' },
      alert('warn', '出于安全考虑，完整密钥仅在此处显示一次，关闭后无法再次查看，请立即妥善保存。'),
      box,
      h('div', {}, h('button', {
        class: 'btn primary',
        type: 'button',
        onclick: () => copyText(secret, 'API Key 已复制'),
      }, icon('copy', 14), '复制密钥'))),
    hideFooter: true,
    onSubmit: async () => {},
  });
}

function openKeyDrawer(ctx, existing, onSaved) {
  const editing = Boolean(existing);
  const selected = new Set(existing?.allowedAgentIds ?? []);
  const agents = ctx.data.agents ?? [];
  const agentList = agents.length
    ? h('div', { class: 'check-list grant-groups' }, agents.map(agent =>
      h('label', { class: 'check' },
        h('input', { type: 'checkbox', name: 'allowedAgentIds', value: agent.id, checked: selected.has(agent.id) }),
        h('span', { class: 'check-id' }, agent.name),
        h('span', { class: 'check-desc mono' }, agent.id))))
    : h('div', { class: 'field-hint' }, '暂无可授权的智能体。');

  const expireField = editing ? null : field('有效期', select('expiresInDays', [
    ['', '永久有效'],
    ['7', '7 天'],
    ['30', '30 天'],
    ['90', '90 天'],
    ['365', '365 天'],
  ], '', { required: false }));

  drawer({
    title: editing ? `编辑 API Key：${existing.name}` : '创建 API Key',
    description: '外部调用时实际可访问的智能体 = Key 授权范围 ∩ 归属账号当前权限。',
    submitText: editing ? '保存修改' : '生成 API Key',
    content: h('div', { class: 'form' },
      field('名称', input('name', { value: existing?.name ?? '', maxlength: 120, placeholder: '例如：企微机器人 / ERP 问数集成' })),
      expireField,
      field('授权智能体', agentList, { optional: '留空表示全部可用智能体', hint: '建议按业务集成最小化勾选需要调用的智能体。' })),
    async onSubmit(form) {
      const allowedAgentIds = form.getAll('allowedAgentIds');
      if (editing) {
        await api('/api-keys/' + encodeURIComponent(existing.id), {
          method: 'PUT',
          body: {
            name: form.get('name').trim(),
            allowedAgentIds,
            enabled: existing.enabled,
          },
        });
        toast('API Key 已更新');
        await onSaved();
      } else {
        const expRaw = form.get('expiresInDays');
        const created = await api('/api-keys', {
          method: 'POST',
          body: {
            name: form.get('name').trim(),
            allowedAgentIds,
            expiresInDays: expRaw ? Number(expRaw) : null,
          },
        });
        await onSaved();
        showSecretDrawer(created);
      }
    },
  });
}

function buildExamplesCard(ctx) {
  const agents = ctx.data.agents ?? [];
  const origin = location.origin;
  let selectedAgentId = agents[0]?.id ?? 'YOUR_AGENT_ID';
  let mode = 'openai';

  const agentSelectWrap = select('exampleAgent',
    agents.length ? agents.map(a => [a.id, `${a.name}（${a.id}）`]) : [['YOUR_AGENT_ID', '暂无可用智能体']],
    selectedAgentId, { required: false });
  const agentSelect = agentSelectWrap.querySelector('select');

  const tabs = h('div', { class: 'tabs', role: 'tablist' });
  const codeEl = h('pre', { class: 'code mono', style: { minHeight: 'auto', padding: '14px', overflowX: 'auto' } });

  function snippets() {
    if (mode === 'openai') {
      return `curl -X POST "${origin}/api/v1/chat/completions" \\
  -H "Authorization: Bearer ahk_YOUR_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${selectedAgentId}",
    "stream": false,
    "messages": [
      { "role": "user", "content": "请总结 ST-001 最近产量" }
    ]
  }'`;
    }
    return `curl -X POST "${origin}/api/v1/agents/${selectedAgentId}/invoke" \\
  -H "X-API-Key: ahk_YOUR_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "input": "请总结 ST-001 最近产量",
    "stream": false
  }'`;
  }

  function paint() {
    for (const btn of tabs.children) {
      btn.setAttribute('aria-selected', btn.dataset.mode === mode ? 'true' : 'false');
    }
    codeEl.textContent = snippets();
  }

  for (const [key, label] of [['openai', 'OpenAI 兼容 (/api/v1/chat/completions)'], ['native', '原生调用 (/api/v1/agents/{id}/invoke)']]) {
    tabs.append(h('button', {
      type: 'button', role: 'tab', dataset: { mode: key },
      onclick: () => { mode = key; paint(); },
    }, label));
  }
  agentSelect.addEventListener('change', () => {
    selectedAgentId = agentSelect.value;
    paint();
  });
  paint();

  return h('section', { class: 'card' },
    h('div', { class: 'card-head' },
      h('div', { class: 'card-title' }, '快速接入示例'),
      h('button', {
        class: 'btn sm secondary', type: 'button',
        onclick: () => copyText(codeEl.textContent, '示例命令已复制'),
      }, icon('copy', 13), '复制代码')),
    h('div', { class: 'card-body form', style: { gap: '12px' } },
      h('p', { class: 'field-hint', style: { margin: 0 } },
        '无论控制台是否开启登录，', h('code', { class: 'mono' }, '/api/v1/**'),
        ' 均强制校验 API Key（支持 ', h('code', { class: 'mono' }, 'Authorization: Bearer'),
        ' 或 ', h('code', { class: 'mono' }, 'X-API-Key'),
        '）。将 ', h('code', { class: 'mono' }, 'stream'), ' 设为 ', h('code', { class: 'mono' }, 'true'),
        ' 即可启用实时 SSE 流式输出；', h('code', { class: 'mono' }, 'GET /api/v1/models'),
        ' 与 ', h('code', { class: 'mono' }, 'GET /api/v1/agents'), ' 可列出当前 Key 可调用的智能体。'),
      field('选择智能体', agentSelectWrap, { optional: '将智能体 ID 作为 model 或路径参数' }),
      tabs,
      codeEl));
}

export async function ApiKeysView(el, ctx) {
  ctx.setActions(h('button', {
    class: 'btn primary',
    onclick: () => openKeyDrawer(ctx, null, () => ctx.rerender()),
  }, icon('plus'), '创建 API Key'));

  const keys = await api('/api-keys');
  const agentNameById = new Map((ctx.data.agents ?? []).map(a => [a.id, a.name]));

  const keysCard = h('section', { class: 'card' },
    h('div', { class: 'card-head' },
      h('div', { class: 'card-title' }, 'API Key 列表', h('span', { class: 'count' }, keys.length))),
    h('div', { class: 'card-body flush' }, keys.length
      ? h('div', { class: 'table-wrap' }, h('table', { class: 'table' },
        h('thead', {}, h('tr', {},
          h('th', {}, '名称'),
          h('th', {}, '密钥前缀'),
          ctx.authEnabled() ? h('th', {}, '归属') : null,
          h('th', {}, '授权智能体'),
          h('th', {}, '状态'),
          h('th', {}, '最近使用'),
          h('th', { class: 'cell-actions' }, '操作'))),
        h('tbody', {}, keys.map(item => {
          const statusNode = item.expired
            ? tag('已过期', 'err')
            : (item.enabled ? tag('启用', 'ok') : tag('停用', 'warn'));
          const scopeNode = item.allowedAgentIds?.length
            ? h('div', { class: 'cap-tags' }, item.allowedAgentIds.map(id => tag(agentNameById.get(id) ?? id, 'info')))
            : tag('全部可用智能体', 'neutral');
          return h('tr', {},
            h('td', {},
              h('div', { class: 'cell-main' }, item.name),
              h('div', { class: 'cell-sub' }, item.expiresAt ? `有效期至 ${absoluteTime(item.expiresAt)}` : '永久有效')),
            h('td', { class: 'mono muted' }, item.keyPrefix),
            ctx.authEnabled() ? h('td', { class: 'muted' }, ctx.ownerLabel(item.ownerId)) : null,
            h('td', {}, scopeNode),
            h('td', {}, statusNode),
            h('td', { class: 'cell-time' }, item.lastUsedAt ? relativeTime(item.lastUsedAt) : '尚未使用'),
            h('td', { class: 'cell-actions' },
              h('button', { class: 'btn sm secondary', onclick: () => openKeyDrawer(ctx, item, () => ctx.rerender()) }, '编辑'),
              h('button', {
                class: 'btn sm secondary',
                onclick: async () => {
                  try {
                    await api('/api-keys/' + encodeURIComponent(item.id), {
                      method: 'PUT',
                      body: { name: item.name, allowedAgentIds: item.allowedAgentIds, enabled: !item.enabled },
                    });
                    toast(item.enabled ? 'API Key 已停用' : 'API Key 已启用');
                    ctx.rerender();
                  } catch (failure) { toast(failure.message, 'error'); }
                },
              }, item.enabled ? '停用' : '启用'),
              h('button', {
                class: 'btn sm ghost',
                onclick: async () => {
                  const ok = await confirmDialog({
                    title: '删除 API Key',
                    message: `删除「${item.name}」后，使用该密钥的外部集成将立即失效（401），无法恢复。`,
                    confirmText: '删除',
                    danger: true,
                  });
                  if (!ok) return;
                  try {
                    await api('/api-keys/' + encodeURIComponent(item.id), { method: 'DELETE' });
                    toast('API Key 已删除');
                    ctx.rerender();
                  } catch (failure) { toast(failure.message, 'error'); }
                },
              }, '删除')));
        }))))
      : empty('key', '还没有 API Key', '创建 API Key 后，外部系统即可通过 OpenAI 兼容或原生接口调用已构建的智能体。',
        h('button', { class: 'btn primary', onclick: () => openKeyDrawer(ctx, null, () => ctx.rerender()) }, icon('plus'), '创建 API Key'))));

  el.append(h('div', { class: 'stack' }, keysCard, buildExamplesCard(ctx)));
}
