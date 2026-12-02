export async function api(path, { method = 'GET', body } = {}) {
  const init = { method };
  if (body instanceof FormData) init.body = body;
  else if (body !== undefined) {
    init.body = JSON.stringify(body);
    init.headers = { 'Content-Type': 'application/json' };
  }
  const response = await fetch('/api' + path, init);
  const text = await response.text();
  let value = {};
  try { value = text ? JSON.parse(text) : {}; } catch { value = {}; }
  if (!response.ok) {
    throw new Error(value.message || value.error || `请求失败（HTTP ${response.status}）`);
  }
  return value;
}
