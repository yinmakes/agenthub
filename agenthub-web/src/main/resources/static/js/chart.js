/* 原生 SVG 交互式图表渲染器（零外部依赖，兼容 strict CSP）。支持 bar / line / pie。 */

const SVG_NS = 'http://www.w3.org/2000/svg';
const PALETTE = ['#0b6b54', '#175cd3', '#d97706', '#7c3aed', '#0891b2', '#e11d48', '#4f46e5', '#65a30d'];
const TYPE_LABEL = { bar: '柱状图', line: '折线图', pie: '饼图' };
let chartSeq = 0;

function svgEl(tag, attrs = {}, text) {
  const el = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v !== null && v !== undefined) el.setAttribute(k, String(v));
  }
  if (text !== undefined) el.textContent = String(text);
  return el;
}

function domEl(tag, cls, text) {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  if (text !== undefined) el.textContent = text;
  return el;
}

function formatNum(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return '0';
  if (Math.abs(n) >= 10000) return n.toLocaleString('zh-CN', { maximumFractionDigits: 1 });
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 2 });
}

function niceMax(rawMax) {
  if (!Number.isFinite(rawMax) || rawMax <= 0) return 10;
  const magnitude = Math.pow(10, Math.floor(Math.log10(rawMax)));
  const normalized = rawMax / magnitude;
  let nice;
  if (normalized <= 1) nice = 1;
  else if (normalized <= 1.2) nice = 1.2;
  else if (normalized <= 1.5) nice = 1.5;
  else if (normalized <= 2) nice = 2;
  else if (normalized <= 2.5) nice = 2.5;
  else if (normalized <= 3) nice = 3;
  else if (normalized <= 4) nice = 4;
  else if (normalized <= 5) nice = 5;
  else if (normalized <= 6) nice = 6;
  else if (normalized <= 8) nice = 8;
  else nice = 10;
  return nice * magnitude;
}

function parseSpec(rawJson) {
  try {
    const spec = JSON.parse(rawJson);
    if (!spec || typeof spec !== 'object') return null;
    const type = String(spec.type ?? '').toLowerCase();
    if (!TYPE_LABEL[type]) return null;
    const labels = Array.isArray(spec.labels) ? spec.labels.map(String) : [];
    const series = Array.isArray(spec.series)
      ? spec.series.filter(s => s && Array.isArray(s.values)).map(s => ({
        name: String(s.name ?? '数值'),
        values: labels.map((_, idx) => {
          const n = Number(s.values[idx]);
          return Number.isFinite(n) ? n : 0;
        }),
      }))
      : [];
    if (!labels.length || !series.length) return null;
    return {
      type,
      title: String(spec.title ?? '数据图表'),
      unit: spec.unit ? String(spec.unit) : '',
      labels,
      series,
    };
  } catch {
    return null;
  }
}

function showTip(tip, stage, event, htmlLines) {
  tip.replaceChildren(...htmlLines);
  tip.hidden = false;
  const rect = stage.getBoundingClientRect();
  const x = event.clientX - rect.left;
  const y = event.clientY - rect.top;
  const tipWidth = tip.offsetWidth || 120;
  const left = x + 14 + tipWidth > rect.width ? Math.max(8, x - tipWidth - 12) : x + 14;
  const top = Math.max(8, y - 42);
  tip.style.left = `${left}px`;
  tip.style.top = `${top}px`;
}

function tipLines(title, entries, unit) {
  const nodes = [domEl('div', 'chart-tip-title', title)];
  for (const { name, value, color, extra } of entries) {
    const row = domEl('div', 'chart-tip-row');
    const swatch = domEl('span', 'chart-swatch');
    swatch.style.background = color;
    const text = `${name}：${formatNum(value)}${unit ? ' ' + unit : ''}${extra ? '（' + extra + '）' : ''}`;
    row.append(swatch, domEl('span', '', text));
    nodes.push(row);
  }
  return nodes;
}

function renderBar(spec, stage, tip) {
  const W = 680;
  const H = 260;
  const padL = 56;
  const padR = 20;
  const padT = 24;
  const padB = 42;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const allValues = spec.series.flatMap(s => s.values);
  const maxVal = niceMax(Math.max(...allValues, 0));
  const ticks = 4;
  const svg = svgEl('svg', { viewBox: `0 0 ${W} ${H}`, class: 'chart-svg', role: 'img', 'aria-label': spec.title });

  for (let i = 0; i <= ticks; i++) {
    const val = (maxVal / ticks) * i;
    const y = padT + plotH - (plotH * i) / ticks;
    svg.append(svgEl('line', {
      x1: padL, y1: y, x2: W - padR, y2: y,
      stroke: i === 0 ? '#d0d5dd' : '#eaecf0',
      'stroke-width': 1,
      'stroke-dasharray': i === 0 ? null : '3 3',
    }));
    svg.append(svgEl('text', {
      x: padL - 8, y: y + 4, 'text-anchor': 'end', fill: '#667085', 'font-size': 11,
    }, formatNum(val)));
  }

  const groupCount = spec.labels.length;
  const seriesCount = spec.series.length;
  const slotW = plotW / groupCount;
  const groupW = Math.min(slotW * 0.72, seriesCount === 1 ? 68 : 110);
  const barGap = seriesCount > 1 ? 4 : 0;
  const barW = Math.max(8, (groupW - barGap * (seriesCount - 1)) / seriesCount);
  const showValues = groupCount <= 10 && seriesCount <= 2;

  spec.labels.forEach((label, gIdx) => {
    const center = padL + slotW * gIdx + slotW / 2;
    const startX = center - (barW * seriesCount + barGap * (seriesCount - 1)) / 2;

    spec.series.forEach((s, sIdx) => {
      const value = Math.max(0, s.values[gIdx]);
      const h = (value / maxVal) * plotH;
      const x = startX + sIdx * (barW + barGap);
      const y = padT + plotH - h;
      const color = PALETTE[sIdx % PALETTE.length];
      const rect = svgEl('rect', {
        x, y, width: barW, height: Math.max(h, 1.5),
        rx: Math.min(5, barW / 2), fill: color, class: 'chart-bar',
      });
      rect.addEventListener('pointermove', ev => {
        showTip(tip, stage, ev, tipLines(label, [{ name: s.name, value: s.values[gIdx], color }], spec.unit));
      });
      rect.addEventListener('pointerleave', () => { tip.hidden = true; });
      svg.append(rect);

      if (showValues && value > 0) {
        svg.append(svgEl('text', {
          x: x + barW / 2, y: Math.max(12, y - 6),
          'text-anchor': 'middle', fill: '#344054', 'font-size': 11, 'font-weight': 500,
        }, formatNum(value)));
      }
    });

    const shortLabel = label.length > 10 ? label.slice(0, 9) + '…' : label;
    const axisText = svgEl('text', {
      x: center, y: H - 16, 'text-anchor': 'middle', fill: '#475467', 'font-size': 11.5,
    }, shortLabel);
    axisText.append(svgEl('title', {}, label));
    svg.append(axisText);
  });

  return svg;
}

function renderLine(spec, stage, tip) {
  const W = 680;
  const H = 260;
  const padL = 56;
  const padR = 24;
  const padT = 24;
  const padB = 42;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const allValues = spec.series.flatMap(s => s.values);
  const maxVal = niceMax(Math.max(...allValues, 0));
  const minVal = Math.min(0, Math.min(...allValues, 0));
  const range = Math.max(maxVal - minVal, 1);
  const ticks = 4;

  const svg = svgEl('svg', { viewBox: `0 0 ${W} ${H}`, class: 'chart-svg', role: 'img', 'aria-label': spec.title });
  const gradId = `chart-grad-${++chartSeq}`;
  if (spec.series.length === 1) {
    const defs = svgEl('defs');
    const grad = svgEl('linearGradient', { id: gradId, x1: '0', y1: '0', x2: '0', y2: '1' });
    grad.append(
      svgEl('stop', { offset: '0%', 'stop-color': PALETTE[0], 'stop-opacity': '0.22' }),
      svgEl('stop', { offset: '100%', 'stop-color': PALETTE[0], 'stop-opacity': '0.01' }),
    );
    defs.append(grad);
    svg.append(defs);
  }

  for (let i = 0; i <= ticks; i++) {
    const val = minVal + (range / ticks) * i;
    const y = padT + plotH - (plotH * i) / ticks;
    svg.append(svgEl('line', {
      x1: padL, y1: y, x2: W - padR, y2: y,
      stroke: i === 0 ? '#d0d5dd' : '#eaecf0',
      'stroke-width': 1,
      'stroke-dasharray': i === 0 ? null : '3 3',
    }));
    svg.append(svgEl('text', {
      x: padL - 8, y: y + 4, 'text-anchor': 'end', fill: '#667085', 'font-size': 11,
    }, formatNum(val)));
  }

  const count = spec.labels.length;
  const xAt = idx => (count === 1 ? padL + plotW / 2 : padL + (plotW * idx) / (count - 1));
  const yAt = val => padT + plotH - ((val - minVal) / range) * plotH;

  spec.series.forEach((s, sIdx) => {
    const color = PALETTE[sIdx % PALETTE.length];
    const pts = s.values.map((v, i) => [xAt(i), yAt(v)]);
    const linePath = pts.map(([x, y], i) => `${i === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`).join(' ');
    if (spec.series.length === 1 && pts.length > 1) {
      const areaPath = `${linePath} L${pts[pts.length - 1][0].toFixed(1)},${(padT + plotH).toFixed(1)} L${pts[0][0].toFixed(1)},${(padT + plotH).toFixed(1)} Z`;
      svg.append(svgEl('path', { d: areaPath, fill: `url(#${gradId})` }));
    }
    svg.append(svgEl('path', {
      d: linePath, fill: 'none', stroke: color, 'stroke-width': 2.4,
      'stroke-linecap': 'round', 'stroke-linejoin': 'round',
    }));

    pts.forEach(([x, y], i) => {
      const dot = svgEl('circle', {
        cx: x, cy: y, r: 4, fill: '#fff', stroke: color, 'stroke-width': 2.2, class: 'chart-dot',
      });
      dot.addEventListener('pointermove', ev => {
        const entries = spec.series.map((ser, idx) => ({
          name: ser.name, value: ser.values[i], color: PALETTE[idx % PALETTE.length],
        }));
        showTip(tip, stage, ev, tipLines(spec.labels[i], entries, spec.unit));
      });
      dot.addEventListener('pointerleave', () => { tip.hidden = true; });
      svg.append(dot);
    });
  });

  const labelStep = Math.max(1, Math.ceil(count / 10));
  spec.labels.forEach((label, i) => {
    if (i % labelStep !== 0 && i !== count - 1) return;
    const text = svgEl('text', {
      x: xAt(i), y: H - 16, 'text-anchor': 'middle', fill: '#475467', 'font-size': 11,
    }, label.length > 10 ? label.slice(-5) : label);
    text.append(svgEl('title', {}, label));
    svg.append(text);
  });

  return svg;
}

function renderPie(spec, stage, tip) {
  const W = 240;
  const H = 220;
  const cx = 120;
  const cy = 110;
  const outerR = 88;
  const innerR = 52;
  const values = spec.series[0].values.map(v => Math.max(0, v));
  const total = values.reduce((acc, v) => acc + v, 0) || 1;
  const svg = svgEl('svg', { viewBox: `0 0 ${W} ${H}`, class: 'chart-svg chart-svg-pie', role: 'img', 'aria-label': spec.title });

  const arcPoint = (r, angle) => [cx + r * Math.cos(angle), cy + r * Math.sin(angle)];
  let cursor = -Math.PI / 2;

  values.forEach((val, idx) => {
    if (val <= 0) return;
    const fraction = val / total;
    const color = PALETTE[idx % PALETTE.length];
    const pct = `${(fraction * 100).toFixed(1)}%`;
    let shape;
    if (fraction >= 0.9999) {
      shape = svgEl('circle', {
        cx, cy, r: (outerR + innerR) / 2, fill: 'none', stroke: color, 'stroke-width': outerR - innerR, class: 'chart-slice',
      });
    } else {
      const end = cursor + fraction * Math.PI * 2;
      const large = fraction > 0.5 ? 1 : 0;
      const [x1, y1] = arcPoint(outerR, cursor);
      const [x2, y2] = arcPoint(outerR, end);
      const [x3, y3] = arcPoint(innerR, end);
      const [x4, y4] = arcPoint(innerR, cursor);
      const d = `M${x1},${y1} A${outerR},${outerR} 0 ${large} 1 ${x2},${y2} L${x3},${y3} A${innerR},${innerR} 0 ${large} 0 ${x4},${y4} Z`;
      shape = svgEl('path', { d, fill: color, stroke: '#fff', 'stroke-width': 2, class: 'chart-slice' });
      cursor = end;
    }
    shape.addEventListener('pointermove', ev => {
      showTip(tip, stage, ev, tipLines(spec.labels[idx], [{ name: spec.series[0].name, value: val, color, extra: pct }], spec.unit));
    });
    shape.addEventListener('pointerleave', () => { tip.hidden = true; });
    svg.append(shape);
  });

  svg.append(svgEl('text', { x: cx, y: cy - 6, 'text-anchor': 'middle', fill: '#667085', 'font-size': 11.5 }, '合计'));
  svg.append(svgEl('text', { x: cx, y: cy + 14, 'text-anchor': 'middle', fill: '#101828', 'font-size': 15, 'font-weight': 650 },
    `${formatNum(total)}${spec.unit ? ' ' + spec.unit : ''}`));

  const legend = domEl('div', 'chart-pie-legend');
  values.forEach((val, idx) => {
    const row = domEl('div', 'chart-pie-item');
    const swatch = domEl('span', 'chart-swatch');
    swatch.style.background = PALETTE[idx % PALETTE.length];
    const pct = `${((val / total) * 100).toFixed(1)}%`;
    row.append(
      swatch,
      domEl('span', 'chart-pie-name', spec.labels[idx]),
      domEl('span', 'chart-pie-val mono', `${formatNum(val)}${spec.unit ? ' ' + spec.unit : ''}`),
      domEl('span', 'chart-pie-pct mono', pct),
    );
    legend.append(row);
  });

  const wrap = domEl('div', 'chart-pie-wrap');
  wrap.append(svg, legend);
  return { wrap, svg };
}

function buildDataTable(spec) {
  const table = domEl('table', 'chart-table');
  const thead = domEl('thead');
  const headRow = domEl('tr');
  headRow.append(domEl('th', '', '类目'));
  for (const s of spec.series) {
    headRow.append(domEl('th', 'num', spec.unit ? `${s.name}（${spec.unit}）` : s.name));
  }
  thead.append(headRow);
  const tbody = domEl('tbody');
  spec.labels.forEach((label, idx) => {
    const tr = domEl('tr');
    tr.append(domEl('td', '', label));
    for (const s of spec.series) {
      tr.append(domEl('td', 'num mono', formatNum(s.values[idx])));
    }
    tbody.append(tr);
  });
  table.append(thead, tbody);
  return table;
}

function downloadSvg(svg, title) {
  const serializer = new XMLSerializer();
  const content = serializer.serializeToString(svg);
  const blob = new Blob([content], { type: 'image/svg+xml;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${(title || 'chart').replace(/[^\p{L}\p{N}_-]+/gu, '_')}.svg`;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export function renderChart(rawJson) {
  const spec = parseSpec(rawJson);
  if (!spec) {
    const fallback = domEl('div', 'chart-card chart-loading');
    fallback.textContent = '图表数据解析中…';
    return fallback;
  }

  const card = domEl('figure', 'chart-card');
  const head = domEl('div', 'chart-head');
  const titleWrap = domEl('div', 'chart-title-wrap');
  const badge = domEl('span', 'badge', TYPE_LABEL[spec.type]);
  badge.dataset.tone = 'accent';
  titleWrap.append(domEl('figcaption', 'chart-title', spec.title), badge);
  if (spec.unit) titleWrap.append(domEl('span', 'chart-unit', `单位：${spec.unit}`));

  const tableWrap = domEl('div', 'chart-table-wrap');
  tableWrap.hidden = true;
  tableWrap.append(buildDataTable(spec));

  const toggleBtn = domEl('button', 'btn sm ghost', '查看数据');
  toggleBtn.type = 'button';
  toggleBtn.addEventListener('click', () => {
    tableWrap.hidden = !tableWrap.hidden;
    toggleBtn.textContent = tableWrap.hidden ? '查看数据' : '收起数据';
  });

  const exportBtn = domEl('button', 'btn sm secondary', '下载 SVG');
  exportBtn.type = 'button';

  const actions = domEl('div', 'chart-actions');
  actions.append(toggleBtn, exportBtn);
  head.append(titleWrap, actions);

  const stage = domEl('div', 'chart-stage');
  const tip = domEl('div', 'chart-tooltip');
  tip.hidden = true;

  let svg;
  if (spec.type === 'pie') {
    const pie = renderPie(spec, stage, tip);
    svg = pie.svg;
    stage.append(pie.wrap, tip);
  } else {
    svg = spec.type === 'line' ? renderLine(spec, stage, tip) : renderBar(spec, stage, tip);
    stage.append(svg, tip);
    if (spec.series.length > 1) {
      const legend = domEl('div', 'chart-legend');
      spec.series.forEach((s, idx) => {
        const item = domEl('span', 'chart-legend-item');
        const swatch = domEl('span', 'chart-swatch');
        swatch.style.background = PALETTE[idx % PALETTE.length];
        item.append(swatch, domEl('span', '', s.name));
        legend.append(item);
      });
      stage.append(legend);
    }
  }

  exportBtn.addEventListener('click', () => downloadSvg(svg, spec.title));
  card.append(head, stage, tableWrap);
  return card;
}
