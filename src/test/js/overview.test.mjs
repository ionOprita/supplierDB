// Run with: node --test src/test/js/overview.test.mjs
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';

const infoTooltip = `data:text/javascript;base64,${Buffer.from(await readFile(new URL('../../main/resources/static/js/info-tooltip.js', import.meta.url), 'utf8')).toString('base64')}`;
const chartTheme = `data:text/javascript;base64,${Buffer.from(await readFile(new URL('../../main/resources/static/js/chart-theme.js', import.meta.url), 'utf8')).toString('base64')}`;
const source = (await readFile(new URL('../../main/resources/static/js/overview.js', import.meta.url), 'utf8')).replace("'./info-tooltip.js'", JSON.stringify(infoTooltip)).replace("'./chart-theme.js'", JSON.stringify(chartTheme));
const {initOverview, overviewCalendar} = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`);
const FIRST = 'company:first';
const SECOND = 'company:second';

class Element {
  constructor(tag = '') {
    this.tag = tag;
    this.children = [];
    this.attributes = new Map();
    this.listeners = new Map();
    this.dataset = {};
    this.hidden = false;
    this.disabled = false;
    this.text = '';
    this.value = '';
  }
  set textContent(value) { this.text = String(value); this.children = []; }
  get textContent() { return this.text + this.children.map(child => child.textContent).join(''); }
  appendChild(child) { this.children.push(child); return child; }
  contains(node) { return this === node || this.children.some(child => child.contains(node)); }
  replaceChildren(...children) { this.text = ''; this.children = children; }
  setAttribute(name, value) { this.attributes.set(name, String(value)); }
  getAttribute(name) { return this.attributes.get(name); }
  addEventListener(name, listener) { this.listeners.set(name, listener); }
  removeEventListener(name, listener) {
    if (this.listeners.get(name) === listener) this.listeners.delete(name);
  }
  dispatch(name, event = {}) { event.target ??= this; return this.listeners.get(name)?.(event); }
}

function report(overrides = {}) {
  return {month: '2026-11', throughDate: '2026-11-03', days: ['2026-11-01', '2026-11-02', '2026-11-03'],
    companies: [{key: FIRST, name: 'First Company', orders: [3, 0, 12], returns: [0, 2, 1]},
      {key: SECOND, name: 'Second Company', orders: [2, 1, 0], returns: [4, 0, 1]}],
    unassignedReturns: 0, ...overrides};
}

function fullMonthReport(month, overrides = {}) {
  const days = overviewCalendar(month);
  return report({month, days, throughDate: days.at(-1),
    companies: [{key: FIRST, name: 'First Company', orders: days.map(() => 1), returns: days.map(() => 0)},
      {key: SECOND, name: 'Second Company', orders: days.map(() => 2), returns: days.map(() => 1)}], ...overrides});
}

function fixture() {
  let focused;
  const createElement = tag => {
    const node = new Element(tag);
    node.focus = () => { focused = node; };
    return node;
  };
  const elements = Object.fromEntries(['Dashboard', 'Month', 'MonthSelect', 'MonthPicker', 'PickerYear', 'PickerMonths',
    'PreviousYear', 'NextYear', 'RangeSelect', 'RangePicker', 'RangeForm', 'RangeFrom', 'RangeTo', 'RangeError',
    'Refresh', 'Status', 'Unassigned', 'Empty', 'Companies']
    .map(suffix => [`overview${suffix}`, createElement()]));
  elements.overviewEmpty.hidden = true;
  elements.overviewUnassigned.hidden = true;
  elements.overviewMonthSelect.disabled = true;
  elements.overviewMonthPicker.hidden = true;
  elements.overviewRangeSelect.disabled = true;
  elements.overviewRangePicker.hidden = true;
  elements.overviewRangePicker.appendChild(elements.overviewRangeForm);
  elements.overviewRangeForm.replaceChildren(elements.overviewRangeFrom, elements.overviewRangeTo, elements.overviewRangeError);
  elements.overviewMonthPicker.replaceChildren(elements.overviewPreviousYear, elements.overviewPickerYear,
    elements.overviewNextYear, elements.overviewPickerMonths);
  function find(node, id) {
    if (node.id === id) return node;
    for (const child of node.children) {
      const found = find(child, id);
      if (found) return found;
    }
    return null;
  }
  const documentListeners = new Map();
  const document = {getElementById: id => elements[id] ?? find(elements.overviewCompanies, id),
    createElement,
    addEventListener(type, listener) {
      const listeners = documentListeners.get(type) ?? new Set();
      listeners.add(listener);
      documentListeners.set(type, listeners);
    },
    removeEventListener(type, listener) { documentListeners.get(type)?.delete(listener); }};
  const dispatch = (type, event = {}) => {
    event.target ??= document;
    for (const listener of documentListeners.get(type) ?? []) listener(event);
    return event;
  };
  const requests = [];
  const charts = [];
  const chartState = {attempts: 0, failOnAttempt: null};
  class Chart {
    constructor(canvas, config) {
      if (++chartState.attempts === chartState.failOnAttempt) throw new Error('Chart unavailable');
      Object.assign(this, {canvas, config, destroyed: false});
      charts.push(this);
    }
    update(mode) { this.updates ??= []; this.updates.push(mode); }
    destroy() { this.destroyed = true; }
  }
  const fetch = (url, options) => new Promise((resolve, reject) => requests.push({url, options, resolve, reject}));
  const theme = {muted: '#abcdef', other: '#123456'};
  const controller = initOverview({document, fetch, Chart, window: document,
    getComputedStyle: () => ({getPropertyValue: name => name === '--muted' ? theme.muted : theme.other})});
  const byId = suffix => document.getElementById(`overview${suffix}`);
  const respond = (index, data, status = 200) => requests[index].resolve({ok: status < 400, status, json: async () => data});
  const activeCharts = () => charts.filter(chart => !chart.destroyed);
  const chart = metric => activeCharts().find(chart => chart.canvas.id === `overview${metric}Chart`);
  const select = (metric, key, filter = 'Company') => {
    const input = byId(`${metric}${filter}`);
    input.value = key;
    return input.dispatch('change');
  };
  const monthChoice = month => byId('PickerMonths').children.find(button => button.dataset.month === month);
  const selectMonth = month => {
    if (byId('MonthPicker').hidden) byId('MonthSelect').dispatch('click');
    const difference = Number(month.slice(0, 4)) - Number(byId('PickerYear').textContent);
    const arrow = byId(difference < 0 ? 'PreviousYear' : 'NextYear');
    for (let step = 0; step < Math.abs(difference); step++) arrow.dispatch('click');
    const target = monthChoice(month);
    assert.ok(target, `Missing month choice ${month}`);
    return byId('PickerMonths').dispatch('click', {target});
  };
  const selectRange = (from, to) => {
    if (byId('RangePicker').hidden) byId('RangeSelect').dispatch('click');
    byId('RangeFrom').value = from;
    byId('RangeTo').value = to;
    return byId('RangeForm').dispatch('submit', {preventDefault() {}});
  };
  return {controller, theme, requests, charts, chartState, byId, respond, activeCharts, chart, select, dispatch,
    documentListeners, monthChoice, selectMonth, selectRange, focused: () => focused};
}

test('builds complete 28, 29, 30 and 31 day calendars without local timezone shifts', () => {
  for (const [month, length] of [['2026-02', 28], ['2028-02', 29], ['2026-11', 30], ['2026-12', 31]]) {
    const days = overviewCalendar(month);
    assert.equal(days.length, length);
    assert.equal(days[0], `${month}-01`);
    assert.equal(days.at(-1), `${month}-${length}`);
  }
  for (const month of ['', 'bad', '2026-00', '2026-13', '2026-1', null]) assert.throws(() => overviewCalendar(month));
});

test('theme changes repaint both current charts without resetting selections or requesting data', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  page.select('Orders', SECOND);
  const charts = page.activeCharts();
  const datasets = charts.map(chart => chart.config.data.datasets);
  page.theme.muted = '#aabbcc'; page.theme.other = '#112233';
  page.dispatch('app:themechange');
  assert.deepEqual(page.activeCharts(), charts);
  assert.equal(page.requests.length, 1);
  assert.equal(page.byId('OrdersCompany').value, SECOND);
  assert.equal(page.byId('Month').textContent, 'November 2026');
  charts.forEach((chart, index) => {
    assert.equal(chart.config.data.datasets, datasets[index]);
    assert.deepEqual(chart.updates, ['none']);
    assert.equal(chart.config.options.scales.x.ticks.color, '#aabbcc');
    assert.equal(chart.config.options.scales.y.grid.color, '#112233');
    assert.equal(chart.config.options.plugins.tooltip.backgroundColor, '#112233');
  });
  page.controller.destroy();
  page.dispatch('app:themechange');
  charts.forEach(chart => assert.deepEqual(chart.updates, ['none']));
  assert.equal(page.documentListeners.get('app:themechange').size, 0);
});

test('default report shows exactly two charts with a separate exact daily line for each company', async () => {
  const page = fixture();
  assert.equal(page.requests[0].url, '/app/overview');
  assert.equal(page.requests[0].options.cache, 'no-store');
  assert.equal(page.byId('Refresh').disabled, true);
  assert.equal(page.byId('MonthSelect').disabled, true);
  assert.equal(page.byId('Dashboard').getAttribute('aria-busy'), 'true');
  page.respond(0, report());
  await page.controller.ready;

  assert.equal(page.byId('Month').textContent, 'November 2026');
  assert.equal(page.byId('MonthPicker').hidden, true);
  assert.equal(page.byId('Companies').children.length, 2);
  assert.equal(page.byId('Companies').children[0].getAttribute('aria-labelledby'), 'overviewOrdersTitle');
  assert.equal(page.byId('Companies').children[1].getAttribute('aria-labelledby'), 'overviewReturnsTitle');
  assert.equal(page.activeCharts().length, 2);
  assert.equal(page.byId('OrdersTitle').textContent, 'Orders');
  assert.equal(page.byId('ReturnsTitle').textContent, 'Returns');
  assert.equal(page.byId('OrdersTotal').textContent, '18');
  assert.equal(page.byId('ReturnsTotal').textContent, '8');
  assert.equal(page.byId('OrdersScope').textContent, 'All companies · ordered units · month to date');
  for (const metric of ['Orders', 'Returns']) {
    const select = page.byId(`${metric}Company`);
    assert.equal(select.value, '');
    assert.equal(select.disabled, false);
    assert.deepEqual(select.children.map(option => option.textContent), ['All companies', 'First Company', 'Second Company']);
    assert.deepEqual(select.children.map(option => option.value), ['', FIRST, SECOND]);
    assert.equal(page.chart(metric).config.data.datasets.length, 2);
  }
  const orders = page.chart('Orders').config;
  const returns = page.chart('Returns').config;
  assert.equal(orders.data.labels.length, 30);
  assert.equal(orders.data.labels.at(-1), '2026-11-30');
  assert.deepEqual(orders.data.datasets.map(series => series.label), ['First Company', 'Second Company']);
  assert.deepEqual(orders.data.datasets[0].data.slice(0, 4), [3, 0, 12, null]);
  assert.deepEqual(orders.data.datasets[1].data.slice(0, 4), [2, 1, 0, null]);
  assert.deepEqual(returns.data.datasets[0].data.slice(0, 3), [0, 2, 1]);
  assert.deepEqual(returns.data.datasets[1].data.slice(0, 3), [4, 0, 1]);
  assert.ok(orders.data.datasets.every(series => series.data.slice(3).every(count => count === null)));
  assert.notEqual(orders.data.datasets[0].borderColor, orders.data.datasets[1].borderColor);
  assert.deepEqual(orders.data.datasets.map(series => series.borderColor), returns.data.datasets.map(series => series.borderColor));
  assert.equal(orders.data.datasets[0].fill, false);
  assert.equal(orders.data.datasets[0].cubicInterpolationMode, 'monotone');
  assert.equal(orders.data.datasets[0].spanGaps, false);
  assert.equal(orders.options.scales.y.min, undefined, 'negative source quantities must remain within the automatic axis range');
  assert.equal(orders.options.scales.y.beginAtZero, true);
  assert.equal(orders.options.scales.y.title.text, 'Ordered units');
  assert.equal(returns.options.scales.y.title.text, 'Returned units');
  assert.equal(orders.options.scales.y.ticks.precision, 0);
  assert.equal(orders.options.scales.y.ticks.callback(1.5), '');
  assert.equal(orders.options.scales.x.ticks.color, '#abcdef');
  assert.equal(orders.options.scales.y.grid.color, '#123456');
  assert.equal(orders.options.scales.x.ticks.callback.call({getLabelForValue: () => '2026-11-03'}, 2), '3');
  assert.equal(orders.options.plugins.legend.display, true);
  assert.equal(orders.options.plugins.legend.onClick(), undefined);
  assert.equal(orders.options.plugins.tooltip.callbacks.title([{label: '2026-11-03'}]), '2026-11-03');
  assert.equal(orders.options.plugins.tooltip.callbacks.label({dataset: {label: 'First Company'}, parsed: {y: 12}}), 'First Company: 12 ordered units');
  assert.match(page.byId('OrdersChart').getAttribute('aria-label'), /All companies: daily ordered units.*2026-11-03/);
  assert.equal(page.byId('Unassigned').hidden, true);
  assert.equal(page.byId('Empty').hidden, true);
  assert.equal(page.byId('Status').textContent, '');
  assert.equal(page.byId('Refresh').disabled, false);
  assert.equal(page.byId('MonthSelect').disabled, false);
  assert.equal(page.byId('Dashboard').getAttribute('aria-busy'), 'false');
});

test('each circled info button describes its own units and displayed reporting period', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  assert.equal(page.byId('Context'), null);
  for (const metric of ['Orders', 'Returns']) {
    const button = page.byId(`${metric}Info`);
    const tooltip = page.byId(`${metric}InfoText`);
    assert.equal(button.getAttribute('aria-label'), `About ${metric}`);
    assert.equal(button.getAttribute('aria-describedby'), tooltip.id);
    assert.equal(button.getAttribute('aria-controls'), tooltip.id);
    assert.equal(button.getAttribute('aria-expanded'), 'false');
    assert.equal(tooltip.getAttribute('role'), 'tooltip');
    assert.equal(tooltip.hidden, true);
    assert.match(tooltip.textContent, /through 2026-11-03\. Today is still in progress\./);
  }
  assert.match(page.byId('OrdersInfoText').textContent, /^Daily ordered units.*finalized and returned orders by order date/);
  assert.match(page.byId('OrdersInfoText').textContent, /Returned units are not deducted/);
  assert.match(page.byId('ReturnsInfoText').textContent, /^Daily returned units.*finalized return requests by request date/);
  assert.match(page.byId('ReturnsInfoText').textContent, /without subtracting them from Orders/);
  assert.equal(page.byId('OrdersInfoWrap').children[0], page.byId('OrdersInfo'));
  assert.equal(page.requests.length, 1);
});

test('hover and keyboard focus reveal help and pointer movement onto its text keeps it open', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const wrap = page.byId('OrdersInfoWrap');
  const button = page.byId('OrdersInfo');
  const tooltip = page.byId('OrdersInfoText');
  wrap.dispatch('pointerenter', {pointerType: 'mouse'});
  assert.equal(tooltip.hidden, false);
  assert.equal(button.getAttribute('aria-expanded'), 'true');
  button.dispatch('pointerleave', {relatedTarget: tooltip});
  tooltip.dispatch('pointerenter', {pointerType: 'mouse'});
  page.dispatch('pointerdown', {target: tooltip});
  assert.equal(tooltip.hidden, false);
  wrap.dispatch('pointerleave');
  assert.equal(tooltip.hidden, true);
  button.dispatch('focus');
  assert.equal(tooltip.hidden, false);
  button.dispatch('blur', {relatedTarget: page.byId('OrdersCompany')});
  assert.equal(tooltip.hidden, true);
  assert.equal(page.byId('ReturnsInfoText').hidden, true);
});

test('tap toggles help and Escape or outside dismissal stays effective until existing triggers leave', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const wrap = page.byId('OrdersInfoWrap');
  const button = page.byId('OrdersInfo');
  const tooltip = page.byId('OrdersInfoText');
  wrap.dispatch('pointerenter', {pointerType: 'touch'});
  assert.equal(tooltip.hidden, true, 'touch does not create a persistent hover state');
  button.dispatch('focus');
  button.dispatch('click');
  assert.equal(tooltip.hidden, false, 'the initial touch focus must not make the first click close help');
  button.dispatch('click');
  assert.equal(tooltip.hidden, true, 'a second tap dismisses help even while the button retains focus');
  button.dispatch('focus');
  assert.equal(tooltip.hidden, true);
  button.dispatch('click');
  assert.equal(tooltip.hidden, false);
  wrap.dispatch('pointerenter', {pointerType: 'mouse'});
  const escape = page.dispatch('keydown', {key: 'Escape', defaultPrevented: false,
    preventDefault() { this.defaultPrevented = true; }});
  assert.equal(tooltip.hidden, true);
  assert.equal(escape.defaultPrevented, false, 'help must not consume mobile drawer or native dialog Escape handling');
  button.dispatch('focus');
  wrap.dispatch('pointerenter', {pointerType: 'mouse'});
  assert.equal(tooltip.hidden, true);
  wrap.dispatch('pointerleave');
  assert.equal(tooltip.hidden, true, 'focus still remains on the dismissed control');
  button.dispatch('blur', {relatedTarget: page.byId('Refresh')});
  button.dispatch('focus');
  assert.equal(tooltip.hidden, false);
  page.dispatch('keydown', {key: 'Enter'});
  assert.equal(tooltip.hidden, false);
  page.dispatch('pointerdown', {target: page.byId('Refresh')});
  assert.equal(tooltip.hidden, true);
  button.dispatch('focus');
  assert.equal(tooltip.hidden, true, 'outside dismissal also suppresses the existing focus trigger');
  button.dispatch('blur', {relatedTarget: page.byId('Refresh')});
  wrap.dispatch('pointerenter', {pointerType: 'mouse'});
  assert.equal(tooltip.hidden, false);
});

test('help follows successful reports and retains its old through-date after a failed month change', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const oldInfo = page.byId('OrdersInfoText');
  const oldCopy = oldInfo.textContent;
  page.select('Orders', FIRST);
  assert.equal(page.byId('OrdersInfoText'), oldInfo, 'local filtering preserves the reporting period and help control');
  const failing = page.selectMonth('2026-10');
  page.respond(1, null, 500);
  await failing;
  assert.equal(page.byId('OrdersInfoText'), oldInfo);
  assert.equal(page.byId('OrdersInfoText').textContent, oldCopy);
  page.byId('OrdersInfo').dispatch('focus');
  assert.equal(oldInfo.hidden, false);
  assert.match(page.byId('Status').textContent, /Displayed figures are for November 2026/);
  const retry = page.controller.refresh();
  page.respond(2, fullMonthReport('2026-10'));
  await retry;
  for (const metric of ['Orders', 'Returns']) {
    assert.match(page.byId(`${metric}InfoText`).textContent, /through 2026-10-31\. Full month\./);
    assert.doesNotMatch(page.byId(`${metric}InfoText`).textContent, /Today|2026-11-03/);
    assert.equal(page.byId(`${metric}InfoText`).hidden, true);
  }
});

test('replacing cards cleans up info handlers without accumulating document listeners', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const oldButton = page.byId('OrdersInfo');
  const oldWrap = page.byId('OrdersInfoWrap');
  for (let index = 1; index <= 2; index++) {
    const refreshing = page.controller.refresh();
    page.respond(index, report());
    await refreshing;
    assert.equal(page.documentListeners.get('keydown').size, 1);
    assert.equal(page.documentListeners.get('pointerdown').size, 1);
  }
  assert.equal(oldButton.listeners.size, 0);
  assert.equal(oldWrap.listeners.size, 0);
  const button = page.byId('ReturnsInfo');
  const wrap = page.byId('ReturnsInfoWrap');
  page.controller.destroy();
  assert.equal(button.listeners.size, 0);
  assert.equal(wrap.listeners.size, 0);
  assert.equal(page.documentListeners.get('keydown').size, 0);
  assert.equal(page.documentListeners.get('pointerdown').size, 0);
});

test('each chart independently filters cached company data without fetching or changing the other chart', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const originalOrders = page.chart('Orders');
  const originalReturns = page.chart('Returns');
  const firstColor = originalOrders.config.data.datasets[0].borderColor;
  page.select('Orders', FIRST);
  assert.equal(originalOrders.destroyed, true);
  assert.equal(page.chart('Returns'), originalReturns);
  assert.equal(page.byId('ReturnsCompany').value, '');
  assert.equal(page.byId('OrdersTotal').textContent, '15');
  assert.equal(page.byId('OrdersScope').textContent, 'First Company · ordered units · month to date');
  assert.deepEqual(page.chart('Orders').config.data.datasets.map(series => series.label), ['First Company']);
  assert.equal(page.chart('Orders').config.data.datasets[0].borderColor, firstColor);
  assert.match(page.byId('OrdersChart').getAttribute('aria-label'), /^First Company: daily ordered units/);
  const filteredOrders = page.chart('Orders');
  page.select('Returns', SECOND);
  assert.equal(originalReturns.destroyed, true);
  assert.equal(page.chart('Orders'), filteredOrders);
  assert.equal(page.byId('ReturnsTotal').textContent, '5');
  assert.equal(page.byId('ReturnsScope').textContent, 'Second Company · returned units · month to date');
  assert.deepEqual(page.chart('Returns').config.data.datasets.map(series => series.label), ['Second Company']);
  page.select('Orders', '');
  assert.equal(page.chart('Orders').config.data.datasets.length, 2);
  assert.equal(page.byId('OrdersTotal').textContent, '18');
  assert.equal(page.byId('ReturnsCompany').value, SECOND);
  assert.equal(page.requests.length, 1);
  assert.equal(page.activeCharts().length, 2);
});

test('product filters combine with company filters independently and keep sparse days aligned', async () => {
  const page = fixture();
  const products = [
    {pnk: 'PNK-A', name: 'Air purifier', companyKeys: [FIRST, SECOND], days: [
      {companyKey: FIRST, day: 1, orders: 3, returns: -1},
      {companyKey: FIRST, day: 3, orders: 8, returns: 1},
      {companyKey: SECOND, day: 2, orders: 1, returns: 0}]},
    {pnk: 'PNK-B', name: 'Brush', companyKeys: [FIRST], days: []}
  ];
  page.respond(0, report({products}));
  await page.controller.ready;
  assert.deepEqual(page.byId('OrdersProduct').children.map(option => option.textContent),
    ['All products', 'Air purifier · PNK-A', 'Brush · PNK-B']);
  const returns = page.chart('Returns');

  page.select('Orders', 'PNK-A', 'Product');
  assert.equal(page.chart('Returns'), returns);
  assert.equal(page.byId('OrdersTotal').textContent, '12');
  assert.match(page.byId('OrdersScope').textContent, /All companies · Air purifier · PNK-A/);
  assert.deepEqual(page.chart('Orders').config.data.datasets.map(item => item.data.slice(0, 4)),
    [[3, 0, 8, null], [0, 1, 0, null]]);

  page.select('Returns', FIRST);
  page.select('Returns', 'PNK-A', 'Product');
  assert.deepEqual(page.chart('Returns').config.data.datasets[0].data.slice(0, 4), [-1, 0, 1, null]);
  page.select('Orders', 'PNK-B', 'Product');
  assert.deepEqual(page.chart('Orders').config.data.datasets[0].data.slice(0, 4), [0, 0, 0, null]);
  page.select('Orders', SECOND);
  assert.deepEqual(page.byId('OrdersProduct').children.map(option => option.value), ['', 'PNK-A']);
  assert.equal(page.byId('OrdersProduct').value, '');
  assert.equal(page.byId('OrdersTotal').textContent, '3');
  assert.equal(page.byId('ReturnsProduct').value, 'PNK-A');
  assert.equal(page.requests.length, 1);

  const switching = page.selectMonth('2026-10');
  assert.equal(page.byId('ReturnsProduct').disabled, true);
  page.respond(1, fullMonthReport('2026-10', {products: products.map(product => ({...product, days: []}))}));
  await switching;
  assert.equal(page.byId('ReturnsProduct').value, 'PNK-A');
  assert.equal(page.byId('ReturnsTotal').textContent, '0');
  assert.equal(page.byId('ReturnsProduct').disabled, false);
  page.select('Returns', '', 'Product');
  page.select('Returns', '');
  assert.equal(page.byId('ReturnsTotal').textContent, '31');
});

test('calendar arrows browse one year at a time and only a month choice loads the charts', async () => {
  const page = fixture();
  const trigger = page.byId('MonthSelect');
  const picker = page.byId('MonthPicker');
  const left = page.byId('PreviousYear');
  const right = page.byId('NextYear');
  page.respond(0, report());
  await page.controller.ready;
  trigger.dispatch('click');
  assert.equal(picker.hidden, false);
  assert.equal(trigger.getAttribute('aria-expanded'), 'true');
  assert.equal(page.byId('PickerYear').textContent, '2026');
  assert.equal(page.byId('PickerMonths').children.length, 12);
  assert.equal(page.monthChoice('2026-11').getAttribute('aria-pressed'), 'true');
  assert.equal(page.focused(), page.monthChoice('2026-11'));
  assert.equal(page.monthChoice('2026-12').disabled, true);
  assert.equal(right.disabled, true);
  right.dispatch('click');
  assert.equal(page.byId('PickerYear').textContent, '2026');

  left.dispatch('click');
  assert.equal(page.byId('PickerYear').textContent, '2025');
  assert.equal(page.monthChoice('2025-12').disabled, false);
  assert.equal(right.disabled, false);
  right.dispatch('click');
  assert.equal(page.byId('PickerYear').textContent, '2026');
  assert.equal(page.requests.length, 1);
  assert.equal(page.byId('Month').textContent, 'November 2026');

  const older = page.selectMonth('2025-12');
  assert.equal(page.requests[1].url, '/app/overview?month=2025-12');
  assert.equal(picker.hidden, true);
  assert.equal(trigger.getAttribute('aria-expanded'), 'false');
  assert.equal(trigger.getAttribute('aria-disabled'), 'true');
  assert.equal(page.focused(), trigger);
  trigger.dispatch('click');
  assert.equal(picker.hidden, true);
  page.respond(1, fullMonthReport('2025-12'));
  await older;
  assert.equal(page.byId('Month').textContent, 'December 2025');

  trigger.dispatch('click');
  assert.equal(page.byId('PickerYear').textContent, '2025');
  const escape = page.dispatch('keydown', {key: 'Escape', defaultPrevented: false,
    preventDefault() { this.defaultPrevented = true; }});
  assert.equal(escape.defaultPrevented, true);
  assert.equal(picker.hidden, true);
  assert.equal(page.focused(), trigger);
  trigger.dispatch('click');
  page.dispatch('pointerdown', {target: page.byId('Refresh')});
  assert.equal(picker.hidden, true);
  trigger.dispatch('click');
  page.controller.destroy();
  assert.equal(picker.hidden, true);
  assert.equal(left.listeners.has('click'), false);
  assert.equal(right.listeners.has('click'), false);
  assert.equal(page.documentListeners.get('focusin').size, 0);
});

test('a date range spans the exact days across months and retries after a failed request', async () => {
  const page = fixture();
  const product = {pnk: 'PNK-A', name: 'Air purifier', companyKeys: [FIRST], days: [
    {companyKey: FIRST, day: 1, orders: 2, returns: -1}, {companyKey: FIRST, day: 3, orders: 3, returns: 1}]};
  const monthly = report({products: [product]});
  page.respond(0, monthly);
  await page.controller.ready;
  page.select('Orders', FIRST);
  page.select('Orders', 'PNK-A', 'Product');
  const previous = page.activeCharts();

  const trigger = page.byId('RangeSelect');
  page.byId('MonthSelect').dispatch('click');
  trigger.dispatch('click');
  assert.equal(page.byId('MonthPicker').hidden, true);
  assert.equal(page.byId('RangePicker').hidden, false);
  assert.equal(page.byId('RangeFrom').value, '2026-11-01');
  assert.equal(page.byId('RangeTo').value, '2026-11-03');
  assert.equal(page.byId('RangeTo').max, '2026-11-03');
  assert.equal(page.requests.length, 1);

  const request = '/app/overview?from=2026-10-31&to=2026-11-02';
  const attempt = page.selectRange('2026-10-31', '2026-11-02');
  assert.equal(page.requests[1].url, request);
  assert.equal(page.byId('RangePicker').hidden, true);
  assert.equal(page.focused(), trigger);
  page.respond(1, null, 500);
  await attempt;
  assert.deepEqual(page.activeCharts(), previous);
  assert.equal(page.byId('Month').textContent, 'November 2026');
  assert.match(page.byId('Status').textContent, /Unable to load Oct 31 – Nov 2, 2026/);
  trigger.dispatch('click');
  assert.equal(page.byId('RangeFrom').value, '2026-10-31');
  assert.equal(page.byId('RangeTo').value, '2026-11-02');

  const retry = page.byId('Refresh').dispatch('click');
  const {month, ...data} = monthly;
  const days = ['2026-10-31', '2026-11-01', '2026-11-02'];
  assert.equal(page.requests[2].url, request);
  page.respond(2, {...data, fromDate: days[0], throughDate: days.at(-1), days});
  await retry;
  assert.equal(page.byId('Month').textContent, 'Oct 31 – Nov 2, 2026');
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('OrdersProduct').value, 'PNK-A');
  assert.deepEqual(page.chart('Orders').config.data.datasets[0].data, [2, 0, 3]);
  assert.deepEqual(page.chart('Returns').config.data.labels, days);
  assert.equal(page.byId('OrdersTotal').textContent, '5');
  assert.match(page.byId('OrdersScope').textContent, /period total/);
  const ticks = page.chart('Returns').config.options.scales.x.ticks;
  assert.equal(ticks.callback.call({getLabelForValue: () => days[0]}, 0), 'Oct 31');
  assert.equal(ticks.callback.call({getLabelForValue: () => days[1]}, 1), 'Nov 1');

  const monthSelection = page.selectMonth('2026-11');
  assert.equal(page.requests[3].url, '/app/overview?month=2026-11');
  page.respond(3, monthly);
  await monthSelection;
  assert.equal(page.byId('Month').textContent, 'November 2026');
  assert.match(page.byId('OrdersScope').textContent, /month to date/);
});

test('invalid range dates do not load reports and a one-day range is accepted', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  for (const [from, to] of [['', '2026-11-03'], ['2026-11-03', '2026-11-01'], ['2026-11-01', '2026-11-04'],
    ['2024-02-30', '2024-03-01'], ['2024-01-01', '2025-01-01']]) {
    page.selectRange(from, to);
    assert.equal(page.byId('RangePicker').hidden, false);
    assert.match(page.byId('RangeError').textContent, /366 days/);
    assert.equal(page.requests.length, 1);
  }
  const date = '2024-02-29';
  const selected = page.selectRange(date, date);
  assert.equal(page.requests[1].url, `/app/overview?from=${date}&to=${date}`);
  page.respond(1, {fromDate: date, throughDate: date, days: [date], companies: [], unassignedReturns: 0});
  await selected;
  assert.equal(page.byId('Month').textContent, 'Feb 29, 2024');
  assert.deepEqual(page.chart('Orders').config.data.labels, [date]);
});

test('signed product quantities remain exact, use unit labels, and returns are not deducted from Orders', async () => {
  const page = fixture();
  page.respond(0, report({unassignedReturns: -2, companies: [
    {key: FIRST, name: 'First Company', orders: [10, -2, 0], returns: [3, -1, 0]},
    {key: SECOND, name: 'Second Company', orders: [0, 1, 0], returns: [0, 0, 0]}
  ]}));
  await page.controller.ready;
  assert.equal(page.byId('Status').dataset.state, 'ready');
  assert.deepEqual(page.chart('Orders').config.data.datasets[0].data.slice(0, 4), [10, -2, 0, null]);
  assert.deepEqual(page.chart('Returns').config.data.datasets[0].data.slice(0, 4), [3, -1, 0, null]);
  assert.equal(page.byId('OrdersTotal').textContent, '9');
  assert.equal(page.byId('ReturnsTotal').textContent, '2');
  assert.equal(page.byId('Unassigned').hidden, false);
  assert.match(page.byId('Unassigned').textContent, /-2 returned units could not be assigned.*are excluded/);
  for (const metric of ['Orders', 'Returns']) {
    assert.equal(page.chart(metric).config.options.scales.y.min, undefined);
  }
  const orderTooltip = page.chart('Orders').config.options.plugins.tooltip.callbacks.label;
  const returnTooltip = page.chart('Returns').config.options.plugins.tooltip.callbacks.label;
  assert.equal(orderTooltip({dataset: {label: 'First Company'}, parsed: {y: -2}}), 'First Company: -2 ordered units');
  assert.equal(returnTooltip({dataset: {label: 'First Company'}, parsed: {y: -1}}), 'First Company: -1 returned unit');
  assert.match(page.byId('ReturnsChart').getAttribute('aria-label'), /daily returned units/);
  page.select('Orders', FIRST);
  assert.equal(page.byId('OrdersTotal').textContent, '8', 'ordered product units retain their source total independently of returned units');
  assert.equal(page.byId('ReturnsTotal').textContent, '2');
  assert.equal(page.requests.length, 1);
});

test('month changes and Refresh preserve independent keys and colors despite report reordering', async () => {
  const page = fixture();
  page.respond(0, report({unassignedReturns: 1}));
  await page.controller.ready;
  page.select('Orders', FIRST);
  page.select('Returns', SECOND);
  const orderColor = page.chart('Orders').config.data.datasets[0].borderColor;
  const returnColor = page.chart('Returns').config.data.datasets[0].borderColor;
  const oldOrdersSelect = page.byId('OrdersCompany');
  const oldCharts = page.activeCharts();
  assert.match(page.byId('Unassigned').textContent, /1 returned unit could not be assigned.*is excluded/);
  const switching = page.selectMonth('2026-10');
  await page.controller.refresh();
  assert.equal(page.requests.length, 2);
  assert.equal(page.requests[1].url, '/app/overview?month=2026-10');
  assert.equal(page.byId('OrdersCompany').disabled, true);
  assert.equal(page.byId('ReturnsCompany').disabled, true);
  assert.equal(page.byId('Refresh').disabled, true);
  assert.equal(page.byId('MonthSelect').getAttribute('aria-disabled'), 'true');
  const historical = fullMonthReport('2026-10', {unassignedReturns: 2});
  historical.companies.reverse();
  page.respond(1, historical);
  await switching;
  assert.ok(oldCharts.every(chart => chart.destroyed));
  assert.equal(oldOrdersSelect.listeners.has('change'), false);
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('ReturnsCompany').value, SECOND);
  assert.equal(page.chart('Orders').config.data.datasets[0].borderColor, orderColor);
  assert.equal(page.chart('Returns').config.data.datasets[0].borderColor, returnColor);
  assert.equal(page.byId('OrdersTotal').textContent, '31');
  assert.equal(page.byId('ReturnsTotal').textContent, '31');
  assert.equal(page.byId('OrdersScope').textContent, 'First Company · ordered units · monthly total');
  assert.ok(page.chart('Orders').config.data.datasets[0].data.every(count => count === 1));
  assert.match(page.byId('OrdersInfoText').textContent, /through 2026-10-31\. Full month\./);
  assert.doesNotMatch(page.byId('OrdersInfoText').textContent, /Today/);
  assert.match(page.byId('Unassigned').textContent, /2 returned units could not be assigned.*are excluded/);
  const refreshing = page.byId('Refresh').dispatch('click');
  assert.equal(page.requests[2].url, '/app/overview?month=2026-10');
  page.respond(2, fullMonthReport('2026-10'));
  await refreshing;
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('ReturnsCompany').value, SECOND);
  assert.equal(page.byId('Unassigned').hidden, true);
  assert.equal(page.byId('Unassigned').textContent, '');
  assert.equal(page.activeCharts().length, 2);
});

test('only a disappeared selection resets to All companies while the other selection stays intact', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  page.select('Orders', FIRST);
  page.select('Returns', SECOND);
  const color = page.chart('Returns').config.data.datasets[0].borderColor;
  const refreshing = page.controller.refresh();
  page.respond(1, report({companies: [report().companies[1]]}));
  await refreshing;
  assert.equal(page.byId('OrdersCompany').value, '');
  assert.equal(page.byId('ReturnsCompany').value, SECOND);
  assert.equal(page.byId('OrdersScope').textContent, 'All companies · ordered units · month to date');
  assert.equal(page.byId('OrdersTotal').textContent, '3');
  assert.equal(page.chart('Orders').config.data.datasets[0].borderColor, color);
});

test('duplicate names remain distinct choices, lines and totals through opaque company keys', async () => {
  const page = fixture();
  const data = report();
  data.companies.forEach(company => { company.name = 'Same Company'; });
  page.respond(0, data);
  await page.controller.ready;
  assert.deepEqual(page.byId('OrdersCompany').children.map(option => [option.value, option.textContent]),
    [['', 'All companies'], [FIRST, 'Same Company (1)'], [SECOND, 'Same Company (2)']]);
  assert.deepEqual(page.chart('Orders').config.data.datasets.map(series => series.label), ['Same Company (1)', 'Same Company (2)']);
  page.select('Orders', SECOND);
  assert.equal(page.byId('OrdersTotal').textContent, '3');
  assert.equal(page.chart('Orders').config.data.datasets[0].label, 'Same Company (2)');
  assert.equal(page.chart('Returns').config.data.datasets.length, 2);
});

test('initial HTTP failure is retryable and does not initialize the month picker prematurely', async () => {
  const page = fixture();
  page.respond(0, null, 500);
  await page.controller.ready;
  assert.equal(page.byId('Status').dataset.state, 'error');
  assert.match(page.byId('Status').textContent, /Unable to load.*Refresh to retry/);
  assert.equal(page.charts.length, 0);
  assert.equal(page.byId('MonthSelect').disabled, true);
  const retry = page.byId('Refresh').dispatch('click');
  assert.equal(page.requests[1].url, '/app/overview');
  page.respond(1, report());
  await retry;
  assert.equal(page.byId('Status').dataset.state, 'ready');
  assert.equal(page.activeCharts().length, 2);
  assert.equal(page.byId('MonthSelect').disabled, false);
});

test('failed selection retains old filtered charts, names both months, and retries the requested month', async () => {
  const page = fixture();
  page.respond(0, report({unassignedReturns: 2}));
  await page.controller.ready;
  page.select('Orders', FIRST);
  const cards = page.byId('Companies').children;
  const charts = page.activeCharts();
  const switching = page.selectMonth('2026-10');
  page.requests[1].reject(new Error('Offline'));
  await switching;
  assert.equal(page.byId('Companies').children, cards);
  assert.ok(charts.every(chart => !chart.destroyed));
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('OrdersCompany').disabled, false);
  assert.equal(page.byId('Month').textContent, 'November 2026');
  assert.match(page.byId('Status').textContent, /Unable to load October 2026.*Displayed figures are for November 2026.*Refresh to retry/);
  assert.equal(page.byId('Unassigned').hidden, false);
  const retry = page.byId('Refresh').dispatch('click');
  assert.equal(page.requests[2].url, '/app/overview?month=2026-10');
  page.respond(2, fullMonthReport('2026-10'));
  await retry;
  assert.equal(page.byId('Month').textContent, 'October 2026');
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('Status').textContent, '');
});

test('a disabled month and an outside pointer leave the report month intact', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const cards = page.byId('Companies').children;
  page.byId('MonthSelect').dispatch('click');
  const future = page.monthChoice('2026-12');
  assert.equal(future.disabled, true);
  page.byId('PickerMonths').dispatch('click', {target: future});
  page.dispatch('pointerdown', {target: page.byId('OrdersCompany')});
  assert.equal(page.byId('MonthPicker').hidden, true);
  assert.equal(page.requests.length, 1);
  assert.equal(page.byId('Companies').children, cards);
  assert.equal(page.byId('Month').textContent, 'November 2026');
});

test('current final day remains month to date while historical leap month includes every day', async () => {
  const page = fixture();
  page.respond(0, fullMonthReport('2028-03'));
  await page.controller.ready;
  assert.match(page.byId('OrdersScope').textContent, /month to date/);
  assert.match(page.byId('OrdersInfoText').textContent, /Today is still in progress/);
  const switching = page.selectMonth('2028-02');
  page.respond(1, fullMonthReport('2028-02'));
  await switching;
  assert.equal(page.chart('Orders').config.data.labels.length, 29);
  assert.equal(page.chart('Orders').config.data.labels.at(-1), '2028-02-29');
  assert.equal(page.byId('OrdersTotal').textContent, '87');
  assert.match(page.byId('OrdersScope').textContent, /monthly total/);
  assert.doesNotMatch(page.byId('OrdersInfoText').textContent, /Today/);
});

test('malformed, duplicate-key and incomplete historical reports cannot replace valid charts', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const cards = page.byId('Companies').children;
  const invalid = [report({days: ['2026-11-02', '2026-11-01', '2026-11-03']}),
    report({throughDate: '2026-11-04'}),
    report({companies: [{key: FIRST, name: 'Bad', orders: [1, 2], returns: [0, 0, 0]}]}),
    report({companies: [{key: FIRST, name: 'Bad', orders: [1, 2.5, 3], returns: [0, 0, 0]}]}),
    report({companies: [{key: FIRST, name: 'Bad', orders: [1, null, 3], returns: [0, 0, 0]}]}),
    report({companies: [{name: 'Missing key', orders: [1, 2, 3], returns: [0, 0, 0]}]}),
    report({companies: [report().companies[0], {...report().companies[1], key: FIRST}]})];
  for (const [index, data] of invalid.entries()) {
    const refreshing = page.controller.refresh();
    page.respond(index + 1, data);
    await refreshing;
    assert.equal(page.byId('Status').dataset.state, 'error');
    assert.equal(page.byId('Companies').children, cards);
    assert.equal(page.activeCharts().length, 2);
  }
  for (const [index, data] of [report(), report({month: '2026-10', throughDate: '2026-10-03',
    days: ['2026-10-01', '2026-10-02', '2026-10-03']})].entries()) {
    const refreshing = index === 0 ? page.selectMonth('2026-10') : page.controller.refresh();
    page.respond(invalid.length + index + 1, data);
    await refreshing;
    assert.equal(page.byId('Companies').children, cards);
    assert.equal(page.byId('Status').dataset.state, 'error');
  }
});

test('zero-activity companies retain flat lines and empty reports show two safe empty cards', async () => {
  const page = fixture();
  page.respond(0, report({companies: [{key: FIRST, name: 'Zero Company', orders: [0, 0, 0], returns: [0, 0, 0]}]}));
  await page.controller.ready;
  assert.deepEqual(page.chart('Orders').config.data.datasets[0].data.slice(0, 3), [0, 0, 0]);
  assert.equal(page.byId('OrdersTotal').textContent, '0');
  const oldCharts = page.activeCharts();
  const refreshing = page.controller.refresh();
  page.respond(1, report({companies: []}));
  await refreshing;
  assert.ok(oldCharts.every(chart => chart.destroyed));
  assert.equal(page.byId('Empty').hidden, false);
  assert.equal(page.byId('Companies').children.length, 2);
  assert.equal(page.activeCharts().length, 2);
  for (const metric of ['Orders', 'Returns']) {
    assert.deepEqual(page.chart(metric).config.data.datasets, []);
    assert.equal(page.byId(`${metric}Company`).disabled, true);
    assert.equal(page.byId(`${metric}Company`).value, '');
    assert.equal(page.byId(`${metric}Total`).textContent, '0');
  }
});

test('failed chart creation rolls back replacements without destroying existing charts or selections', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const oldCharts = page.activeCharts();
  page.chartState.failOnAttempt = page.chartState.attempts + 1;
  page.select('Orders', FIRST);
  assert.equal(page.byId('OrdersCompany').value, '');
  assert.equal(page.byId('OrdersTotal').textContent, '18');
  assert.deepEqual(page.activeCharts(), oldCharts);
  assert.match(page.byId('Status').textContent, /Unable to update the chart/);
  page.select('Orders', FIRST);
  assert.equal(page.byId('OrdersCompany').value, FIRST);
  assert.equal(page.byId('Status').textContent, '');
  assert.equal(page.byId('Status').dataset.state, 'ready');
  const filteredCharts = page.activeCharts();
  page.chartState.failOnAttempt = page.chartState.attempts + 2;
  const oldCards = page.byId('Companies').children;
  const refreshing = page.controller.refresh();
  page.respond(1, report());
  await refreshing;
  assert.deepEqual(page.byId('Companies').children, oldCards);
  assert.deepEqual(page.activeCharts(), filteredCharts);
  assert.equal(page.byId('Status').dataset.state, 'error');
});

test('a successful local filter retry preserves the prior stale-report warning', async () => {
  const page = fixture();
  page.respond(0, report());
  await page.controller.ready;
  const refreshing = page.controller.refresh();
  page.respond(1, null, 500);
  await refreshing;
  const staleWarning = page.byId('Status').textContent;
  page.chartState.failOnAttempt = page.chartState.attempts + 1;
  page.select('Orders', FIRST);
  assert.match(page.byId('Status').textContent, /Unable to update the chart/);
  page.select('Orders', FIRST);
  assert.equal(page.byId('Status').textContent, staleWarning);
  assert.equal(page.byId('Status').dataset.state, 'error');
});

test('company labels are safe text and disposal removes chart handlers and ignores pending responses', async () => {
  const page = fixture();
  const name = '<img src=x onerror=alert(1)>';
  page.respond(0, report({companies: [{key: FIRST, name, orders: [0, 1, 0], returns: [0, 0, 0]}]}));
  await page.controller.ready;
  const select = page.byId('OrdersCompany');
  assert.equal(select.children[1].textContent, name);
  assert.equal(select.children[1].children.length, 0);
  page.select('Orders', FIRST);
  assert.equal(page.chart('Orders').config.data.datasets[0].label, name);
  const attempts = page.chartState.attempts;
  const refreshing = page.controller.refresh();
  page.controller.destroy();
  page.respond(1, report());
  await refreshing;
  assert.equal(page.activeCharts().length, 0);
  assert.equal(page.chartState.attempts, attempts);
  assert.equal(select.listeners.has('change'), false);
  assert.equal(page.byId('Refresh').listeners.has('click'), false);
  assert.equal(page.byId('MonthSelect').listeners.has('click'), false);
  await page.controller.refresh();
  assert.equal(page.requests.length, 2);
});
