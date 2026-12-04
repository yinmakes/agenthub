/* 能力接入：连接配置、能力列表与登记抽屉。 */
import { api } from '../api.js';
import { h, icon, tag, kindTag, drawer, confirmDialog, field, select, input, textarea, empty, toast } from '../ui.js';

const KINDS = {
  HTTP: {
    label: 'HTTP 接口', glyph: 'globe',
    desc: '按请求模板调用业务接口，响应按路径取值后交给智能体。',
    env: ['AGENTHUB_HTTP_ORIGIN', 'AGENTHUB_HTTP_TOKEN'],
    operation: '请求路径', placeholder: '/api/orders/{{orderId}}',
  },
  JDBC: {
    label: '数据库', glyph: 'database',
    desc: '只读数据源。技能包中的查询定义会绑定到这个数据源执行，也可以在能力里直接写自定义 SQL。',
    env: ['AGENTHUB_QUERY_JDBC_URL', 'AGENTHUB_QUERY_JDBC_USER', 'AGENTHUB_QUERY_JDBC_PASSWORD'],
    operation: '数据源',
  },
  MCP: {
    label: 'MCP 服务', glyph: 'link',
    desc: '按官方规范（Streamable HTTP）接入 MCP 服务，把其中的工具登记给智能体调用。',
    env: ['AGENTHUB_MCP_ENDPOINT', 'AGENTHUB_MCP_TOKEN'],
    operation: 'MCP 工具名', placeholder: 'search_documents',
  },
};
const AUTH = [['none', '无'], ['bearer', 'Bearer Token'], ['apikey', 'API Key（X-API-Key 请求头）']];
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

function openRegister(ctx, existing) {
  const editing = !!existing;
  const kind = select('kind', Object.entries(KINDS).map(([key, value]) => [key, value.label]), 'HTTP');
  const source = select('source', [['demo', '内置演示'], ['external', '外部连接']], 'demo');
  const id = input('id', { placeholder: 'get_report', maxlength: 32, pattern: '[a-z][a-z0-9_]{0,31}', title: '小写字母开头，字母、数字或下划线' });
  const description = input('description', { placeholder: '读取报表预览结构', maxlength: 300 });
  const operation = input('operation', { placeholder: '/api/demo/report', maxlength: 2000 });
  const operationLabel = h('span', {}, KINDS.HTTP.operation);
  const operationHint = h('div', { class: 'field-hint' });

  const baseUrl = input('baseUrl', { placeholder: 'https://report.example.com', maxlength: 500 });
  const method = select('method', METHODS, 'GET');
  const auth = select('auth', AUTH, 'none');
  const httpToken = input('credentialRef', { placeholder: 'REPORT_API_TOKEN', maxlength: 64, required: false });
  const headers = h('div', { class: 'kv-rows' });
  const body = textarea('bodyTemplate', '', { rows: 4, maxlength: 16000, required: false, placeholder: '{"reportId": "{{reportId}}"}' });
  const pick = input('pick', { placeholder: '$.data', maxlength: 300, required: false });
  const httpStatus = h('div', { class: 'field-hint' });
  const httpCheck = h('button', { class: 'btn secondary', type: 'button' }, icon('check'), '测试连接');
  const httpSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, 'HTTP 连接'),
    field('服务地址', baseUrl, { hint: '留空则使用部署默认来源。地址中不能带凭据或查询参数。' }),
    grid(field('请求方法', method), field('鉴权方式', auth)),
    field('凭据引用名', httpToken, { hint: '部署配置中的环境变量名，例如 REPORT_API_TOKEN；实际值不在这里填写。' }),
    field('请求头', headers, { optional: '非敏感项' }),
    h('div', {}, h('button', { class: 'btn sm secondary', type: 'button', onclick: () => headerRow(headers) }, icon('plus'), '添加请求头')),
    field('请求体模板', body, { optional: 'POST / PUT 时使用' }),
    field('响应取值路径', pick, { optional: '留空返回整个响应', hint: 'JSONPath，例如 $.data.items[0]。' }),
    h('div', { class: 'check-row' }, httpCheck, httpStatus));

  const url = input('url', { placeholder: 'jdbc:postgresql://127.0.0.1:5432/dms', maxlength: 1000 });
  const username = input('username', { placeholder: 'report_reader', maxlength: 200 });
  const password = input('credentialRef', { placeholder: 'DMS_DB_PASSWORD', maxlength: 64, required: false });
  const jdbcStatus = h('div', { class: 'field-hint' });
  const jdbcCheck = h('button', { class: 'btn secondary', type: 'button' }, icon('check'), '测试连接');
  const jdbcSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, '数据库连接'),
    field('JDBC URL', url, { hint: '只读数据源的地址，不能内嵌密码。' }),
    grid(field('用户名', username, { hint: '建议使用只读账号。' }), field('密码引用名', password, { hint: '部署配置中的环境变量名；密码本身不在这里填写。' })),
    h('div', { class: 'check-row' }, jdbcCheck, jdbcStatus));

  const sql = textarea('sql', '', { rows: 6, maxlength: 16384, required: false, placeholder: 'SELECT dept, SUM(amount) AS total\nFROM fact_expense WHERE period BETWEEN :start AND :end\nGROUP BY dept' });
  const sqlHint = h('div', { class: 'field-hint' });
  const paramTypes = h('div', { class: 'param-types', hidden: true });
  const sqlSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, '自定义 SQL'),
    field('SQL 语句', sql, { optional: '可选', hint: sqlHint }),
    paramTypes);

  const endpoint = input('endpoint', { placeholder: 'https://mcp.example.com/mcp', maxlength: 500 });
  const mcpToken = input('credentialRef', { placeholder: 'MCP_TOKEN', maxlength: 64, required: false });
  const discover = h('button', { class: 'btn secondary', type: 'button' }, icon('search'), '发现 MCP 工具');
  const discovered = h('div', { class: 'discovered' });
  const mcpSection = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, 'MCP 服务'),
    field('服务地址', endpoint, { hint: '留空则使用部署默认服务。' }),
    field('令牌引用名', mcpToken, { hint: '部署配置中的环境变量名；实际值不在这里填写。' }));

  const kindSelect = kind.querySelector('select');
  const sourceSelect = source.querySelector('select');
  const authSelect = auth.querySelector('select');
  const methodSelect = method.querySelector('select');

  const current = () => {
    const external = sourceSelect.value === 'external';
    const capability = { id: id.value.trim(), description: description.value.trim(), kind: kindSelect.value,
      source: sourceSelect.value, operation: operation.value.trim() };
    if (kindSelect.value === 'HTTP' && external && baseUrl.value.trim()) {
      capability.http = { method: methodSelect.value, baseUrl: baseUrl.value.trim(), auth: authSelect.value,
        credentialRef: authSelect.value === 'none' ? null : httpToken.value.trim(), headers: collectHeaders(headers),
        bodyTemplate: body.value.trim() || null, pick: pick.value.trim() || null };
    }
    if (kindSelect.value === 'JDBC' && (external || sql.value.trim())) {
      const types = {};
      paramTypes.querySelectorAll('select').forEach(control => { if (control.value !== 'text') types[control.dataset.param] = control.value; });
      capability.jdbc = { url: external ? url.value.trim() : null, username: external ? username.value.trim() : null,
        credentialRef: external ? password.value.trim() : null, sql: sql.value.trim() || null, paramTypes: types };
    }
    if (kindSelect.value === 'MCP' && endpoint.value.trim()) capability.mcp = { endpoint: endpoint.value.trim(), credentialRef: mcpToken.value.trim() || null };
    return capability;
  };

  function sync() {
    const key = kindSelect.value;
    const meta = KINDS[key];
    const external = sourceSelect.value === 'external';
    // 编辑时类型和来源是能力的身份，不允许改；MCP 只支持外部连接。
    kindSelect.disabled = editing;
    sourceSelect.disabled = editing || key === 'MCP';
    if (key === 'MCP') sourceSelect.value = 'external';
    operationLabel.textContent = meta.operation;
    if (key === 'JDBC') { operation.value = 'datasource'; operation.readOnly = true; }
    else { operation.readOnly = false; if (operation.value === 'datasource') operation.value = ''; }
    operation.placeholder = key === 'JDBC' ? '' : (external ? (meta.placeholder ?? '') : '/api/demo/report');
    operationHint.className = 'field-hint';
    operationHint.textContent = key === 'JDBC' ? '登记为一个可查询的数据源；技能包里的查询会绑定到它执行。'
      : key === 'MCP' ? '点击「发现 MCP 工具」后从结果中选择。'
      : external ? '路径可带查询串；{{参数名}} 会成为工具参数，由智能体调用时传入。'
      : '使用内置演示数据，仅用于本机调试。';
    show(httpSection, key === 'HTTP' && external);
    show(jdbcSection, key === 'JDBC' && external);
    show(sqlSection, key === 'JDBC');
    show(mcpSection, key === 'MCP');
    show(mcpDiscover, key === 'MCP');
    discovered.replaceChildren();
    httpToken.required = authSelect.value !== 'none';
  }

  kindSelect.addEventListener('change', sync);
  sourceSelect.addEventListener('change', sync);
  authSelect.addEventListener('change', () => { httpToken.required = authSelect.value !== 'none'; });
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

  const runCheck = async (button, status) => {
    button.disabled = true;
    status.className = 'field-hint';
    status.textContent = '正在测试…';
    try {
      const result = await api('/capabilities/check', { method: 'POST', body: current() });
      status.className = result.warning ? 'field-hint warn' : 'field-hint';
      status.textContent = result.message;
    } catch (failure) {
      status.className = 'field-hint warn';
      status.textContent = failure.message;
    } finally { button.disabled = false; }
  };
  httpCheck.addEventListener('click', () => runCheck(httpCheck, httpStatus));
  jdbcCheck.addEventListener('click', () => runCheck(jdbcCheck, jdbcStatus));
  discover.addEventListener('click', async () => {
    discover.disabled = true;
    const query = new URLSearchParams({ endpoint: endpoint.value.trim(), credentialRef: mcpToken.value.trim() });
    try {
      const tools = await api('/capabilities/mcp-tools?' + query);
      discovered.replaceChildren(...(tools.length ? tools.map(tool => h('button', {
        class: 'btn sm secondary', type: 'button', onclick: () => { operation.value = tool; },
      }, tool)) : [h('span', { class: 'muted' }, '此 MCP 服务没有返回工具')]));
    } catch (failure) {
      discovered.replaceChildren(h('span', { class: 'field-hint warn' }, failure.message));
    } finally { discover.disabled = false; }
  });

  const mcpDiscover = h('div', { class: 'form-section', hidden: true },
    h('h3', { class: 'section-title' }, '工具发现'),
    h('div', { class: 'check-row' }, discover, h('span', { class: 'field-hint' }, '从服务返回的工具列表中选择要登记的工具')),
    discovered);

  /* 编辑时把已有记录填进表单；标识、类型和来源保持原值并锁定。 */
  function fill(capability) {
    kindSelect.value = capability.kind;
    sourceSelect.value = capability.source;
    id.value = capability.id;
    id.readOnly = true;
    description.value = capability.description ?? '';
    operation.value = capability.operation ?? '';
    const detail = capability[capability.kind.toLowerCase()] ?? {};
    if (capability.kind === 'HTTP') {
      methodSelect.value = detail.method ?? 'GET';
      authSelect.value = detail.auth ?? 'none';
      baseUrl.value = detail.baseUrl ?? '';
      httpToken.value = detail.credentialRef ?? '';
      body.value = detail.bodyTemplate ?? '';
      pick.value = detail.pick ?? '';
      const entries = Object.entries(detail.headers ?? {});
      entries.forEach(([name, value]) => headerRow(headers, name, value));
      if (!entries.length) headerRow(headers);
    } else if (capability.kind === 'JDBC') {
      url.value = detail.url ?? '';
      username.value = detail.username ?? '';
      password.value = detail.credentialRef ?? '';
      sql.value = detail.sql ?? '';
    } else if (capability.kind === 'MCP') {
      endpoint.value = detail.endpoint ?? '';
      mcpToken.value = detail.credentialRef ?? '';
    }
  }

  drawer({
    title: editing ? '编辑能力' : '登记能力',
    description: editing
      ? '标识、类型和来源不可修改。保存后重新校验连接，已绑定它的智能体在下次运行时使用新配置。'
      : '能力描述一个可供智能体调用的连接。连接凭据保存在部署配置中，不会写入能力记录。',
    submitText: editing ? '保存' : '登记',
    size: 'wide',
    content: h('div', { class: 'form-stack' },
      h('div', { class: 'form-section' },
        h('h3', { class: 'section-title' }, '基本信息'),
        grid(field('类型', kind), field('来源', source)),
        field('能力标识', id, { hint: editing ? '标识是工具名的一部分，登记后不能修改。' : '小写字母开头，只能包含字母、数字和下划线。' }),
        field('用途', description),
        field(operationLabel, operation, { hint: operationHint })),
      httpSection, jdbcSection, sqlSection, mcpSection, mcpDiscover),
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
  // 参数类型下拉由 SQL 重新生成，再把已保存的类型填回去。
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
  ctx.setActions(h('button', { class: 'btn primary', onclick: () => openRegister(ctx) }, icon('plus'), '登记能力'));
  const data = ctx.data;

  const tiles = h('div', { class: 'tiles' }, Object.entries(KINDS).map(([kind, meta]) => {
    const configured = !!data.externalSources[kind.toLowerCase()];
    return h('div', { class: 'card tile' },
      h('div', { class: 'tile-top' },
        h('div', { class: 'tile-title' }, icon(meta.glyph), meta.label),
        h('span', { class: 'tile-status', 'data-tone': configured ? 'ok' : 'warn' },
          h('span', { class: 'dot', 'data-tone': configured ? 'ok' : 'warn' }), configured ? '部署默认连接已配置' : '未配置部署默认连接')),
      h('div', { class: 'tile-desc' }, meta.desc, ' 登记时留空连接信息则使用部署默认项：',
        ...meta.env.flatMap((code, index) => (index ? ['、'] : []).concat(h('code', {}, code)))));
  }));

  const cardBody = h('div', { class: 'card-body flush' });
  el.append(
    h('section', {}, h('h2', { class: 'section-title' }, '连接配置'), tiles),
    h('section', {}, h('h2', { class: 'section-title' }, '已登记能力 ', h('span', { class: 'badge', 'data-tone': 'neutral' }, String(data.capabilities.length))),
      h('div', { class: 'card' }, cardBody)));

  if (!data.capabilities.length) {
    cardBody.append(empty('plug', '还没有登记能力', '能力可以是 HTTP 接口、只读数据库或 MCP 服务中的工具。',
      h('button', { class: 'btn primary', onclick: () => openRegister(ctx) }, icon('plus'), '登记能力')));
    return;
  }
  const rows = data.capabilities.map(capability => h('tr', {},
    h('td', {}, h('span', { class: 'cell-main mono' }, capability.id)),
    h('td', {}, kindTag(capability.kind)),
    h('td', {}, tag(capability.source === 'demo' ? '内置演示' : '外部连接', capability.source === 'demo' ? 'neutral' : 'accent')),
    h('td', {}, h('span', { class: 'truncate mono', title: connectionOf(capability) }, connectionOf(capability))),
    h('td', {}, h('span', { class: 'truncate', title: capability.description }, capability.description || '—')),
    h('td', { class: 'cell-actions' },
      h('button', { class: 'btn sm secondary', onclick: () => openRegister(ctx, capability) }, '编辑'),
      h('button', { class: 'btn sm ghost', onclick: () => remove(ctx, capability) }, '删除'))));
  const table = h('table', { class: 'table' },
    h('thead', {}, h('tr', {}, h('th', {}, '能力标识'), h('th', {}, '类型'), h('th', {}, '来源'), h('th', {}, '连接'), h('th', {}, '用途'), h('th', { class: 'cell-actions' }, '操作'))),
    h('tbody', {}, rows));
  cardBody.append(h('div', { class: 'table-wrap' }, table));
}
