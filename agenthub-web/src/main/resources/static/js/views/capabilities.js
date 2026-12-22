/* 能力接入：统一列表、行内测试连接与产品化登记/编辑抽屉。 */
import { api } from '../api.js';
import { h, icon, kindTag, visibilityTag, drawer, confirmDialog, field, select, input, textarea, empty, alert, toast } from '../ui.js';

const KINDS = {
  HTTP: {
    label: 'HTTP 接口',
    subtitle: '调用 REST / 业务接口',
    glyph: 'globe',
    idPlaceholder: 'order_status',
    descPlaceholder: '按订单号查询状态与明细',
    operationPlaceholder: '/api/orders/{{orderId}}',
  },
  JDBC: {
    label: '数据库',
    subtitle: '只读 JDBC 数据源',
    glyph: 'database',
    idPlaceholder: 'dms_readonly',
    descPlaceholder: '生产报表只读数据库',
    operationPlaceholder: '',
  },
  MCP: {
    label: 'MCP 服务',
    subtitle: 'Streamable HTTP 工具',
    glyph: 'link',
    idPlaceholder: 'docs_search',
    descPlaceholder: '检索企业知识库文档',
    operationPlaceholder: 'search_documents',
  },
};
const AUTH = [['none', '无'], ['bearer', 'Bearer Token'], ['apikey', 'API Key（X-API-Key）']];
const METHODS = [['GET', 'GET'], ['POST', 'POST'], ['PUT', 'PUT']];
const PARAM = /(?<![:\w]):([a-z][a-z0-9_]*)/g;

function grid(...fields) { return h('div', { class: 'form-grid' }, fields); }

/* 隐藏区块时同时禁用其中的控件，这样既不参与校验也不会被提交。 */
function show(section, visible) {
  section.hidden = !visible;
  section.querySelectorAll('input, select, textarea, button').forEach(control => { control.disabled = !visible; });
}

function headerRow(headers, name = '', value = '') {
  const row = h('div', { class: 'kv-row' },
    h('input', { class: 'input', placeholder: 'Header-Name', value: name, maxlength: 64, 'aria-label': '请求头名' }),
    h('input', { class: 'input', placeholder: '取值，可含 {{参数}}', value, maxlength: 2000, 'aria-label': '请求头取值' }),
    h('button', { class: 'btn ghost', type: 'button', 'aria-label': '删除', onclick: () => row.remove() }, icon('x', 14)));
  headers.append(row);
}

function collectHeaders(headers) {
  const result = {};
  headers.querySelectorAll('.kv-row').forEach(row => {
    const [name, value] = row.querySelectorAll('input');
    if (name.value.trim()) result[name.value.trim()] = value.value;
  });
  return result;
}

function hostOf(url) {
  try { return new URL(url.replace(/^jdbc:/, '')).host || url; } catch { return url; }
}

function connectionOf(capability) {
  const detail = capability[capability.kind.toLowerCase()];
  if (capability.kind === 'JDBC' && capability.jdbc?.sql?.trim()) return '自定义 SQL · ' + (detail?.url ? hostOf(detail.url) : '演示库');
  if (capability.source === 'demo') return '内置演示';
  if (capability.kind === 'HTTP') return detail ? `${(detail.method ?? 'GET').toUpperCase()} ${hostOf(detail.baseUrl)}${capability.operation}` : '部署默认来源';
  if (capability.kind === 'JDBC') return detail?.url ? hostOf(detail.url) : '部署默认数据源';
  return detail?.endpoint ? hostOf(detail.endpoint) : '部署默认服务';
}

function suggestIdFromTool(tool) {
  return String(tool ?? '')
    .toLowerCase()
    .replace(/[^a-z0-9_]+/g, '_')
    .replace(/^[^a-z]+/, '')
    .replace(/_+$/, '')
    .slice(0, 32);
}

function setCheckBanner(banner, tone, message) {
  if (!message) {
    banner.hidden = true;
    banner.replaceChildren();
    return;
  }
  const glyph = tone === 'ok' ? 'check' : (tone === 'info' ? 'loading' : 'alert');
  banner.hidden = false;
  banner.dataset.tone = tone;
  banner.replaceChildren(icon(glyph, 14), h('span', {}, message));
}

function credentialPicker({ label, namePrefix, directPlaceholder, envPlaceholder, envHint, optional }) {
  let mode = 'direct';
  let hasSecret = false;
  let secretHint = '';

  const secretInput = h('input', {
    class: 'input',
    name: namePrefix + 'Secret',
    type: 'password',
    autocomplete: 'new-password',
    maxlength: 2048,
    placeholder: directPlaceholder,
  });
  const refInput = input(namePrefix + 'CredentialRef', { placeholder: envPlaceholder, maxlength: 64, required: false });
  const directWrap = h('div', { class: 'field' },
    secretInput,
    h('div', { class: 'field-hint' }, '服务端 AES-256-GCM 加密保存，接口、日志与页面永不回显明文。'));
  const envWrap = h('div', { class: 'field' },
    refInput,
    h('div', { class: 'field-hint' }, envHint));

  const tabDirect = h('button', { type: 'button', 'aria-selected': 'true', onclick: () => setMode('direct') }, '直接输入密钥');
  const tabEnv = h('button', { type: 'button', 'aria-selected': 'false', onclick: () => setMode('env') }, '引用环境变量');

  function refreshPlaceholder() {
    secretInput.placeholder = hasSecret
      ? `已加密保存（${secretHint || '****'}），留空则保持不变`
      : directPlaceholder;
  }

  function setMode(next) {
    mode = next === 'env' ? 'env' : 'direct';
    const isDirect = mode === 'direct';
    tabDirect.setAttribute('aria-selected', isDirect ? 'true' : 'false');
    tabEnv.setAttribute('aria-selected', !isDirect ? 'true' : 'false');
    directWrap.hidden = !isDirect;
    envWrap.hidden = isDirect;
  }

  const el = h('div', { class: 'field' },
    h('label', { class: 'field-label' },
      h('span', {}, label), optional && h('span', { class: 'opt' }, optional)),
    h('div', { class: 'tabs', role: 'tablist' }, tabDirect, tabEnv),
    directWrap,
    envWrap);

  setMode('direct');
  return {
    el,
    setMode,
    setRef(val) { refInput.value = val ?? ''; },
    setHasSecret(flag, hint = '') { hasSecret = Boolean(flag); secretHint = hint ?? ''; refreshPlaceholder(); },
    setDisabled(disabled) {
      el.querySelectorAll('input, button').forEach(control => { control.disabled = disabled; });
    },
    values() {
      if (mode === 'direct') {
        return { secret: secretInput.value.trim(), credentialRef: '', clearSecret: false };
      }
      return { secret: '', credentialRef: refInput.value.trim(), clearSecret: true };
    },
  };
}

function openRegister(ctx, existing) {
  const editing = !!existing;
  const sourceValue = existing?.source ?? 'external';
  const isDemo = sourceValue === 'demo';
  const external = !isDemo;
  let selectedKind = existing?.kind ?? 'HTTP';

  /* ---------- 协议选择卡片 / 编辑锁定条 ---------- */
  const kindButtons = Object.entries(KINDS).map(([key, meta]) => h('button', {
    class: 'kind-card', type: 'button', dataset: { kind: key }, 'aria-pressed': key === selectedKind ? 'true' : 'false',
    onclick: () => {
      if (editing) return;
      selectedKind = key;
      for (const btn of kindButtons) btn.setAttribute('aria-pressed', btn.dataset.kind === key ? 'true' : 'false');
      sync();
    },
  },
  h('span', { class: 'kind-card-icon' }, icon(meta.glyph, 17)),
  h('span', { class: 'kind-card-body' },
    h('span', { class: 'kind-card-title' }, meta.label),
    h('span', { class: 'kind-card-sub' }, meta.subtitle))));

  const kindSelector = editing
    ? h('div', { class: 'kind-locked' },
      kindTag(selectedKind),
      h('span', {}, isDemo ? '历史演示记录（类型、标识与来源已锁定）' : '类型与能力标识登记后不可修改'))
    : h('div', { class: 'kind-cards', role: 'group', 'aria-label': '选择能力类型' }, kindButtons);

  /* ---------- 基本信息 ---------- */
  const id = input('id', { placeholder: KINDS[selectedKind].idPlaceholder, maxlength: 32, pattern: '[a-z][a-z0-9_]{0,31}', title: '小写字母开头，字母、数字或下划线' });
  const description = input('description', { placeholder: KINDS[selectedKind].descPlaceholder, maxlength: 300 });
  const authEnabled = ctx.authEnabled();
  const initialVis = editing ? (existing.visibility || 'SHARED') : (authEnabled ? 'PRIVATE' : 'SHARED');
  const visWrap = select('visibility', [
    ['PRIVATE', '私有（仅自己与管理员可见）'],
    ['SHARED', '团队共享（所有构建者可绑定）'],
  ], initialVis, { required: false });
  const visSelect = visWrap.querySelector('select');
  const basicSection = h('div', { class: 'form-section' },
    h('h3', { class: 'section-title' }, '基本信息'),
    grid(
      field('能力标识', id, { hint: editing ? '作为工具名的一部分，不可修改。' : '小写字母开头，支持字母、数字和下划线。' }),
      field('用途描述', description, { hint: '简述该能力做什么，方便智能体理解并调用。' })),
    authEnabled && !isDemo ? field('可见范围', visWrap, { hint: '私有能力仅归属人与管理员可见/绑定；共享能力可供团队其他成员绑定使用，但不可修改或删除。' }) : null,
    isDemo && alert('info', '当前能力为历史内置演示记录，仅支持修改用途描述' + (selectedKind === 'JDBC' ? '和自定义 SQL。' : '。')));

  /* ---------- HTTP ---------- */
  const method = select('method', METHODS, 'GET');
  const baseUrl = input('baseUrl', { placeholder: 'https://api.example.com', maxlength: 500, required: false });
  const httpPath = input('httpPath', { placeholder: KINDS.HTTP.operationPlaceholder, maxlength: 2000 });
  const auth = select('auth', AUTH, 'none');
  const httpCred = credentialPicker({
    label: '鉴权凭据',
    namePrefix: 'http',
    directPlaceholder: '粘贴 Token 或 API Key',
    envPlaceholder: 'REPORT_API_TOKEN',
    envHint: '填写部署环境变量名，实际密钥不会写入能力记录。',
  });
  const headers = h('div', { class: 'kv-rows' });
  const body = textarea('bodyTemplate', '', { rows: 4, maxlength: 16000, required: false, placeholder: '{"orderId": "{{orderId}}"}' });
  const bodyField = field('请求体模板', body, { optional: 'JSON', hint: '支持 {{参数名}} 占位符，自动做 JSON 字符串转义。' });
  const pick = input('pick', { placeholder: '$.data.items[0]', maxlength: 300, required: false });
  const httpBanner = h('div', { class: 'check-banner', hidden: true });
  const httpCheck = h('button', { class: 'btn sm secondary', type: 'button' }, icon('check', 14), '测试连接');
  const httpAdvanced = h('details', { class: 'form-collapse' },
    h('summary', {}, '高级选项（自定义请求头、响应取值路径）'),
    h('div', { class: 'form-collapse-body' },
      field('请求头', headers, { optional: '非敏感项' }),
      h('div', {}, h('button', { class: 'btn sm secondary', type: 'button', onclick: () => headerRow(headers) }, icon('plus', 13), '添加请求头')),
      field('响应取值路径', pick, { optional: '留空返回完整响应', hint: 'JSONPath，例如 $.data.items[0]。' })));

  const httpSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, 'HTTP 连接'),
    h('div', { class: 'field' },
      h('div', { class: 'http-bar' },
        field('方法', method),
        field('服务地址', baseUrl),
        field('请求路径', httpPath)),
      h('div', { class: 'field-hint' }, '路径支持 {{参数名}} 作为工具参数；服务地址留空则使用部署默认 AGENTHUB_HTTP_ORIGIN / AGENTHUB_HTTP_TOKEN。')),
    field('鉴权方式', auth),
    httpCred.el,
    bodyField,
    httpAdvanced,
    h('div', { class: 'check-row' }, httpCheck),
    httpBanner);

  /* ---------- 数据库 (JDBC) ---------- */
  const url = input('url', { placeholder: 'jdbc:postgresql://127.0.0.1:5432/dms', maxlength: 1000, required: false });
  const username = input('username', { placeholder: 'readonly_user', maxlength: 200, required: false });
  const jdbcCred = credentialPicker({
    label: '数据库密码',
    namePrefix: 'jdbc',
    optional: '可选',
    directPlaceholder: '输入只读账号密码（无密码可留空）',
    envPlaceholder: 'DMS_DB_PASSWORD',
    envHint: '填写部署环境变量名；地址中不能内嵌密码。',
  });
  const jdbcBanner = h('div', { class: 'check-banner', hidden: true });
  const jdbcCheck = h('button', { class: 'btn sm secondary', type: 'button' }, icon('check', 14), '测试连接');
  const jdbcConnFields = h('div', { class: 'form', style: { gap: '14px' } },
    field('JDBC URL', url, { hint: '留空使用部署默认 AGENTHUB_QUERY_JDBC_URL / USER / PASSWORD；外部库自动启用 HikariCP 只读连接池。' }),
    field('用户名', username, { hint: '建议使用只读账号。' }),
    jdbcCred.el,
    h('div', { class: 'check-row' }, jdbcCheck),
    jdbcBanner);

  const sql = textarea('sql', '', { rows: 6, maxlength: 16384, required: false, placeholder: 'SELECT dept, SUM(amount) AS total\nFROM fact_expense WHERE period BETWEEN :start AND :end\nGROUP BY dept' });
  const sqlHint = h('div', { class: 'field-hint' }, '用 :参数名 绑定变量；只允许单条 SELECT / WITH，不能带分号。');
  const paramTypes = h('div', { class: 'param-types', hidden: true });
  const sqlCollapse = h('details', { class: 'form-collapse' },
    h('summary', {}, '自定义 SQL 工具（可选）'),
    h('div', { class: 'form-collapse-body' },
      field('SQL 语句', sql, { optional: '可选', hint: sqlHint }),
      paramTypes));

  const jdbcSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, '数据库连接'),
    external && jdbcConnFields,
    sqlCollapse);

  /* ---------- MCP ---------- */
  const endpoint = input('endpoint', { placeholder: 'https://mcp.example.com/mcp', maxlength: 500, required: false });
  const mcpCred = credentialPicker({
    label: '访问令牌',
    namePrefix: 'mcp',
    optional: '可选',
    directPlaceholder: '粘贴 MCP Bearer Token（无鉴权可留空）',
    envPlaceholder: 'MCP_TOKEN',
    envHint: '填写部署环境变量名；留空沿用部署默认令牌。',
  });
  const mcpOperation = input('mcpOperation', { placeholder: KINDS.MCP.operationPlaceholder, maxlength: 2000 });
  const discover = h('button', { class: 'btn sm secondary', type: 'button' }, icon('search', 14), '发现 MCP 工具');
  const discovered = h('div', { class: 'discovered' });
  const mcpBanner = h('div', { class: 'check-banner', hidden: true });
  const mcpSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, 'MCP 服务'),
    field('服务地址', endpoint, { hint: '留空使用部署默认 AGENTHUB_MCP_ENDPOINT。' }),
    mcpCred.el,
    h('div', { class: 'check-row' }, discover, h('span', { class: 'field-hint' }, '连接服务并列出可登记的工具')),
    discovered,
    mcpBanner,
    field('MCP 工具名', mcpOperation, { hint: '可点击上方发现结果自动填入，也会作为运行时工具名的一部分。' }));

  const authSelect = auth.querySelector('select');
  const methodSelect = method.querySelector('select');

  function syncHttpFields() {
    const needsAuth = authSelect.value !== 'none';
    httpCred.el.hidden = !needsAuth;
    httpCred.setDisabled(!needsAuth || httpSection.hidden);
    const isGet = methodSelect.value === 'GET';
    bodyField.hidden = isGet;
    body.disabled = isGet || httpSection.hidden;
  }

  function highlightSelectedTool() {
    const chosen = mcpOperation.value.trim();
    discovered.querySelectorAll('.tool-pill').forEach(pill => {
      pill.setAttribute('aria-pressed', pill.dataset.tool === chosen ? 'true' : 'false');
    });
  }

  const current = () => {
    const operation = selectedKind === 'JDBC'
      ? (existing?.operation === 'production-by-station' ? existing.operation : 'datasource')
      : selectedKind === 'MCP' ? mcpOperation.value.trim() : httpPath.value.trim();
    const capability = {
      id: id.value.trim(),
      description: description.value.trim(),
      kind: selectedKind,
      source: sourceValue,
      operation,
      secret: '',
      clearSecret: false,
      ...(authEnabled && !isDemo ? { visibility: visSelect.value } : {}),
    };
    if (selectedKind === 'HTTP' && external && baseUrl.value.trim()) {
      const cred = authSelect.value === 'none' ? { secret: '', credentialRef: '', clearSecret: true } : httpCred.values();
      capability.http = {
        method: methodSelect.value,
        baseUrl: baseUrl.value.trim(),
        auth: authSelect.value,
        credentialRef: cred.credentialRef || null,
        headers: collectHeaders(headers),
        bodyTemplate: methodSelect.value === 'GET' ? null : (body.value.trim() || null),
        pick: pick.value.trim() || null,
      };
      capability.secret = cred.secret;
      capability.clearSecret = cred.clearSecret;
    }
    if (selectedKind === 'JDBC' && (external || sql.value.trim())) {
      const types = {};
      paramTypes.querySelectorAll('select').forEach(control => { if (control.value !== 'text') types[control.dataset.param] = control.value; });
      const cred = external ? jdbcCred.values() : { secret: '', credentialRef: '', clearSecret: false };
      capability.jdbc = {
        url: external ? url.value.trim() : null,
        username: external ? username.value.trim() : null,
        credentialRef: external ? (cred.credentialRef || null) : null,
        sql: sql.value.trim() || null,
        paramTypes: types,
      };
      if (external) {
        capability.secret = cred.secret;
        capability.clearSecret = cred.clearSecret;
      }
    }
    if (selectedKind === 'MCP') {
      const cred = mcpCred.values();
      if (endpoint.value.trim() || cred.secret || cred.credentialRef || existing?.mcp?.hasSecret) {
        capability.mcp = { endpoint: endpoint.value.trim(), credentialRef: cred.credentialRef || null };
      }
      capability.secret = cred.secret;
      capability.clearSecret = cred.clearSecret;
    }
    return capability;
  };

  function sync() {
    const meta = KINDS[selectedKind];
    if (!editing) {
      id.placeholder = meta.idPlaceholder;
      description.placeholder = meta.descPlaceholder;
    }
    show(httpSection, selectedKind === 'HTTP' && external);
    show(jdbcSection, selectedKind === 'JDBC');
    show(mcpSection, selectedKind === 'MCP');
    syncHttpFields();
    if (selectedKind === 'MCP') highlightSelectedTool();
  }

  authSelect.addEventListener('change', syncHttpFields);
  methodSelect.addEventListener('change', syncHttpFields);
  mcpOperation.addEventListener('input', highlightSelectedTool);
  sql.addEventListener('input', () => {
    const names = [...new Set([...sql.value.replace(/--[^\n]*/g, '').replace(/::\w+/g, '').matchAll(PARAM)].map(match => match[1]))];
    sqlHint.textContent = '用 :参数名 绑定变量；只允许单条 SELECT / WITH，不能带分号。' + (names.length ? ' 每个参数选择传给数据库的类型，默认文本。' : '');
    paramTypes.hidden = !names.length;
    const previous = new Map([...paramTypes.querySelectorAll('select')].map(control => [control.dataset.param, control.value]));
    paramTypes.replaceChildren(...names.map(name => {
      const control = select('type_' + name, [['text', '文本'], ['integer', '整数'], ['number', '小数'], ['date', '日期']], previous.get(name) ?? 'text');
      control.querySelector('select').dataset.param = name;
      return field(name, control, { optional: '参数类型' });
    }));
  });

  const runCheck = async (button, banner) => {
    button.disabled = true;
    setCheckBanner(banner, 'info', '正在测试连接…');
    try {
      const result = await api('/capabilities/check', { method: 'POST', body: current() });
      setCheckBanner(banner, result.warning ? 'warn' : 'ok', result.message);
    } catch (failure) {
      setCheckBanner(banner, 'err', failure.message);
    } finally { button.disabled = false; }
  };
  httpCheck.addEventListener('click', () => runCheck(httpCheck, httpBanner));
  jdbcCheck.addEventListener('click', () => runCheck(jdbcCheck, jdbcBanner));
  discover.addEventListener('click', async () => {
    discover.disabled = true;
    setCheckBanner(mcpBanner, 'info', '正在发现 MCP 工具…');
    discovered.replaceChildren();
    const cred = mcpCred.values();
    try {
      const tools = await api('/capabilities/mcp-tools', {
        method: 'POST',
        body: {
          id: editing ? existing.id : null,
          endpoint: endpoint.value.trim(),
          credentialRef: cred.credentialRef,
          secret: cred.secret,
        },
      });
      if (!tools.length) {
        setCheckBanner(mcpBanner, 'warn', '此 MCP 服务没有返回可用工具。');
        return;
      }
      setCheckBanner(mcpBanner, 'ok', `已发现 ${tools.length} 个工具，请点选要登记的工具。`);
      discovered.replaceChildren(...tools.map(tool => h('button', {
        class: 'tool-pill', type: 'button', dataset: { tool }, 'aria-pressed': tool === mcpOperation.value.trim() ? 'true' : 'false',
        onclick: () => {
          mcpOperation.value = tool;
          if (!editing && !id.value.trim()) id.value = suggestIdFromTool(tool);
          if (!editing && !description.value.trim()) description.placeholder = `调用 MCP 工具 ${tool}`;
          highlightSelectedTool();
        },
      }, tool)));
    } catch (failure) {
      setCheckBanner(mcpBanner, 'err', failure.message);
    } finally { discover.disabled = false; }
  });

  function fill(capability) {
    id.value = capability.id;
    id.readOnly = true;
    description.value = capability.description ?? '';
    const detail = capability[capability.kind.toLowerCase()] ?? {};
    if (capability.kind === 'HTTP') {
      httpPath.value = capability.operation ?? '';
      methodSelect.value = detail.method ?? 'GET';
      authSelect.value = detail.auth ?? 'none';
      baseUrl.value = detail.baseUrl ?? '';
      httpCred.setRef(detail.credentialRef ?? '');
      httpCred.setHasSecret(detail.hasSecret, detail.secretHint);
      httpCred.setMode(detail.hasSecret || !detail.credentialRef ? 'direct' : 'env');
      body.value = detail.bodyTemplate ?? '';
      pick.value = detail.pick ?? '';
      const entries = Object.entries(detail.headers ?? {});
      entries.forEach(([name, value]) => headerRow(headers, name, value));
      if (!entries.length) headerRow(headers);
      if (entries.length || detail.pick) httpAdvanced.open = true;
    } else if (capability.kind === 'JDBC') {
      url.value = detail.url ?? '';
      username.value = detail.username ?? '';
      jdbcCred.setRef(detail.credentialRef ?? '');
      jdbcCred.setHasSecret(detail.hasSecret, detail.secretHint);
      jdbcCred.setMode(detail.hasSecret || !detail.credentialRef ? 'direct' : 'env');
      sql.value = detail.sql ?? '';
      if (detail.sql && detail.sql.trim()) sqlCollapse.open = true;
    } else if (capability.kind === 'MCP') {
      mcpOperation.value = capability.operation ?? '';
      endpoint.value = detail.endpoint ?? '';
      mcpCred.setRef(detail.credentialRef ?? '');
      mcpCred.setHasSecret(detail.hasSecret, detail.secretHint);
      mcpCred.setMode(detail.hasSecret || !detail.credentialRef ? 'direct' : 'env');
    }
  }

  drawer({
    title: editing ? '编辑能力' : '登记能力',
    description: editing
      ? '标识和类型不可修改。保存后重新校验连接，已绑定它的智能体在下次运行时使用新配置。'
      : '选择协议类型并填写连接信息。密钥支持服务端加密保存（永不回显）或引用环境变量。',
    submitText: editing ? '保存修改' : '登记能力',
    size: 'wide',
    content: h('div', { class: 'form-stack' },
      kindSelector,
      basicSection,
      httpSection,
      jdbcSection,
      mcpSection),
    onSubmit: async () => {
      const payload = current();
      if (editing) await api('/capabilities/' + encodeURIComponent(existing.id), { method: 'PUT', body: payload });
      else await api('/capabilities', { method: 'POST', body: payload });
      await ctx.load();
      ctx.rerender();
      toast(editing ? '能力已更新' : '能力已登记');
    },
  });

  if (existing) fill(existing); else headerRow(headers);
  sync();
  sql.dispatchEvent(new Event('input'));
  const savedTypes = existing?.jdbc?.paramTypes ?? {};
  paramTypes.querySelectorAll('select').forEach(control => {
    if (savedTypes[control.dataset.param]) control.value = savedTypes[control.dataset.param];
  });
}

async function remove(ctx, capability) {
  const confirmed = await confirmDialog({
    title: '删除能力',
    message: `删除「${capability.id}」后无法恢复。仍被智能体引用时会被拒绝，需要先解除绑定。`,
    confirmText: '删除',
    danger: true,
  });
  if (!confirmed) return;
  try {
    await api('/capabilities/' + encodeURIComponent(capability.id), { method: 'DELETE' });
    await ctx.load();
    ctx.rerender();
    toast('能力已删除');
  } catch (failure) { toast(failure.message, 'error'); }
}

export function Capabilities(el, ctx) {
  const canBuild = ctx.can('build');
  if (canBuild) {
    ctx.setActions(h('button', { class: 'btn primary', onclick: () => openRegister(ctx) }, icon('plus'), '登记能力'));
  }

  const state = { query: '', kind: 'ALL' };
  const checkState = new Map();
  const testingIds = new Set();

  const search = h('input', {
    class: 'input', type: 'search', placeholder: '搜索能力标识、连接或用途', 'aria-label': '搜索能力',
    oninput: () => { state.query = search.value; paint(); },
  });
  const counts = {};
  const chips = h('div', { class: 'chips', role: 'group', 'aria-label': '按类型筛选' },
    [['ALL', '全部'], ['JDBC', '数据库'], ['HTTP', 'HTTP'], ['MCP', 'MCP']].map(([key, label]) => {
      counts[key] = h('span', { class: 'count' });
      const chip = h('button', {
        class: 'chip', type: 'button', 'aria-pressed': key === state.kind,
        onclick: () => {
          state.kind = key;
          for (const other of chips.children) other.setAttribute('aria-pressed', other === chip ? 'true' : 'false');
          paint();
        },
      }, label, counts[key]);
      return chip;
    }));

  const cardBody = h('div', { class: 'card-body flush' });
  el.append(
    h('div', { class: 'toolbar' },
      h('div', { class: 'toolbar-group' },
        h('div', { class: 'search' }, icon('search'), search),
        chips)),
    h('section', { class: 'card' }, cardBody));

  function agentsUsing(capabilityId) {
    return (ctx.data.agents ?? []).filter(agent => (agent.capabilityIds ?? []).includes(capabilityId));
  }

  async function testOne(capability) {
    if (testingIds.has(capability.id)) return;
    testingIds.add(capability.id);
    paint();
    try {
      const result = await api('/capabilities/check', { method: 'POST', body: capability });
      checkState.set(capability.id, {
        tone: result.warning ? 'warn' : 'ok',
        label: result.warning ? '告警' : '可用',
        message: result.message,
      });
      toast(`${capability.id}：${result.message}`);
    } catch (failure) {
      checkState.set(capability.id, { tone: 'err', label: '失败', message: failure.message });
      toast(`${capability.id}：${failure.message}`, 'error');
    } finally {
      testingIds.delete(capability.id);
      paint();
    }
  }

  function paint() {
    const all = ctx.data.capabilities ?? [];
    counts.ALL.textContent = all.length;
    counts.JDBC.textContent = all.filter(c => c.kind === 'JDBC').length;
    counts.HTTP.textContent = all.filter(c => c.kind === 'HTTP').length;
    counts.MCP.textContent = all.filter(c => c.kind === 'MCP').length;

    if (!all.length) {
      cardBody.replaceChildren(empty('plug', '还没有登记能力', '能力可以是 HTTP 接口、只读数据库或 MCP 服务中的工具。',
        canBuild ? h('button', { class: 'btn primary', onclick: () => openRegister(ctx) }, icon('plus'), '登记能力') : null));
      return;
    }

    const q = state.query.trim().toLowerCase();
    const list = all.filter(capability => {
      if (state.kind !== 'ALL' && capability.kind !== state.kind) return false;
      if (!q) return true;
      const conn = connectionOf(capability).toLowerCase();
      return capability.id.toLowerCase().includes(q)
        || (capability.description ?? '').toLowerCase().includes(q)
        || conn.includes(q);
    });

    if (!list.length) {
      cardBody.replaceChildren(empty('search', '没有匹配的能力', '调整搜索关键词或筛选条件。'));
      return;
    }

    const rows = list.map(capability => {
      const conn = connectionOf(capability);
      const checked = checkState.get(capability.id);
      const refs = agentsUsing(capability.id);
      const testing = testingIds.has(capability.id);
      const actionNodes = [];
      if (canBuild) {
        actionNodes.push(h('button', {
          class: 'btn sm secondary', type: 'button', disabled: testing,
          onclick: () => testOne(capability),
        }, testing ? '测试中…' : '测试'));
      }
      if (ctx.canManage(capability)) {
        actionNodes.push(h('button', { class: 'btn sm secondary', onclick: () => openRegister(ctx, capability) }, '编辑'));
        actionNodes.push(h('button', { class: 'btn sm ghost', onclick: () => remove(ctx, capability) }, '删除'));
      }
      if (!actionNodes.length) actionNodes.push(h('span', { class: 'muted' }, '只读'));

      return h('tr', {},
        h('td', {},
          h('div', { class: 'item-title' },
            h('span', { class: 'cell-main mono' }, capability.id),
            ctx.authEnabled() ? visibilityTag(capability.visibility) : null),
          ctx.authEnabled() ? h('div', { class: 'cell-sub' }, ctx.ownerLabel(capability.ownerId)) : null),
        h('td', {}, kindTag(capability.kind)),
        h('td', {}, h('div', { class: 'conn-cell' },
          h('span', { class: 'truncate mono', title: conn }, conn),
          checked && h('span', { class: 'badge', 'data-tone': checked.tone, title: checked.message }, checked.label))),
        h('td', {}, h('span', { class: 'truncate', title: capability.description }, capability.description || '—')),
        h('td', {}, refs.length
          ? h('div', { class: 'ref-links' }, refs.map(agent => h('a', {
            class: 'ref-link', href: '#/agents/' + encodeURIComponent(agent.id), title: agent.name,
          }, agent.name)))
          : h('span', { class: 'muted' }, '—')),
        h('td', { class: 'cell-actions' }, actionNodes));
    });

    const table = h('table', { class: 'table' },
      h('thead', {}, h('tr', {},
        h('th', {}, '能力标识'),
        h('th', {}, '类型'),
        h('th', {}, '连接'),
        h('th', {}, '用途'),
        h('th', {}, '引用智能体'),
        h('th', { class: 'cell-actions' }, '操作'))),
      h('tbody', {}, rows));
    cardBody.replaceChildren(h('div', { class: 'table-wrap' }, table));
  }

  paint();
}
