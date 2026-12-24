// Run with: node --test src/test/js/product-performance.test.mjs
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {setImmediate} from 'node:timers/promises';
import test from 'node:test';

// Load the browser module without introducing a frontend package/build dependency.
const moduleUrl = source => `data:text/javascript;base64,${Buffer.from(source).toString('base64')}`;
const common = moduleUrl(await readFile(new URL('../../main/resources/static/js/common.js', import.meta.url), 'utf8'));
const tableCommon = moduleUrl((await readFile(new URL('../../main/resources/static/js/table-common.js', import.meta.url), 'utf8'))
  .replace('"./common.js"', JSON.stringify(common)));
const infoTooltip = moduleUrl(await readFile(new URL('../../main/resources/static/js/info-tooltip.js', import.meta.url), 'utf8'));
const columnControls = moduleUrl(await readFile(new URL('../../main/resources/static/js/product-performance-columns.js', import.meta.url), 'utf8'));
const source = await readFile(new URL('../../main/resources/static/js/product-performance.js', import.meta.url), 'utf8');
const {formatPerformanceValue: format, formatPerformancePeriod: formatPeriod,
  visiblePerformanceRows, normalizePerformancePeriod, initProductPerformance} = await import(moduleUrl(source
    .replace("'./common.js'", JSON.stringify(common))
    .replace("'./table-common.js'", JSON.stringify(tableCommon))
    .replace("'./info-tooltip.js'", JSON.stringify(infoTooltip))
    .replace("'./product-performance-columns.js'", JSON.stringify(columnControls))));
const lifetimeReviewColumn = {
  key: 'lifetimeReviews', label: 'Lifetime reviews', type: 'reviewSummary',
  description: 'Reviews published through the end of this row, using the latest stored rating for each review.'
};

test('formats numeric values like the spreadsheet, including fractional percentages', () => {
  assert.equal(format(43488, 'integer'), '43,488');
  assert.equal(format(149.9, 'decimal'), '149.90');
  assert.equal(format(0.0267, 'percent'), '2.67%');
  assert.equal(format(1.2255, 'percent'), '122.55%');
  assert.equal(format('SUPER HOT', 'text'), 'SUPER HOT');
});

test('distinguishes unavailable metrics from real zero values', () => {
  for (const type of ['integer', 'decimal', 'percent', 'date', 'text', 'reviewSummary']) {
    for (const value of [null, undefined, '']) assert.equal(format(value, type), '—');
  }
  for (const value of [NaN, Infinity, '123']) assert.equal(format(value, 'integer'), '—');
  assert.equal(format(0, 'integer'), '0');
  assert.equal(format(0, 'decimal'), '0.00');
  assert.equal(format(0, 'percent'), '0.00%');
});

test('formats lifetime review counts and ratings together', () => {
  assert.equal(format({count: 0, averageRating: null}, 'reviewSummary'), '0 reviews · —');
  assert.equal(format({count: 1, averageRating: 5}, 'reviewSummary'), '1 review · 5.00 ★');
  assert.equal(format({count: 120, averageRating: 4.75}, 'reviewSummary'), '120 reviews · 4.75 ★');
  assert.equal(format({count: 1_200, averageRating: null}, 'reviewSummary'), '1,200 reviews · —');
});

test('shows ambiguous offer cells without treating them as numbers', async t => {
  const page = await openPage(t);
  const data = report(5);
  data.groups[0].columns.push({key: 'stock', label: 'Stock', type: 'integer'},
    {key: 'salesPrice', label: 'Sales Price (incl. VAT)', type: 'decimal'});
  data.rows = [
    performanceRow('2026-09-07', {stock: 0, salesPrice: 19.875, auto_clicks: 5, total_clicks: 5}),
    performanceRow('2026-09-14', {stock: '???', salesPrice: '???', auto_clicks: 6, total_clicks: 6}),
    performanceRow('2026-09-21', {stock: null, salesPrice: null, auto_clicks: 7, total_clicks: 7})
  ];
  await page.respond(0, data);
  const rows = page.byId('Body').children;
  assert.deepEqual(rows.map(row => row.children[1].textContent), ['0', '???', '—']);
  assert.deepEqual(rows.map(row => row.children[2].textContent), ['19.88', '???', '—']);
  assert.equal(rows[1].children[1].getAttribute('aria-label'),
    'Multiple matching offers in the latest daily snapshot');
  assert.equal(rows[1].children[2].getAttribute('aria-label'),
    'Multiple matching offers in a daily snapshot for this period');
});

test('period-average Sales Price ambiguity can describe an earlier daily snapshot while Stock still refers to the latest', async t => {
  const page = await openPage(t, '30days');
  const data = report(5, '2026-09-01');
  data.groups[0].columns.push({key: 'stock', label: 'Stock', type: 'integer'},
    {key: 'salesPrice', label: 'Sales Price (incl. VAT)', type: 'decimal'});
  data.rows = [
    performanceRow('2026-09-01', {stock: 7, salesPrice: '???', auto_clicks: 5, total_clicks: 5}, {}, 30),
    performanceRow('2026-10-02', {stock: '???', salesPrice: '???', auto_clicks: 5, total_clicks: 5}, {}, 30)
  ];
  await page.respond(0, data);
  const rows = page.byId('Body').children;
  assert.equal(rows[0].children[1].textContent, '7');
  assert.equal(rows[0].children[2].textContent, '???');
  assert.equal(rows[0].children[2].title, 'Multiple matching offers in a daily snapshot for this period');
  assert.equal(rows[0].children[2].getAttribute('aria-label'), rows[0].children[2].title);
  assert.equal(rows[1].children[1].title, 'Multiple matching offers in the latest daily snapshot');
  assert.equal(rows[1].children[2].title, 'Multiple matching offers in a daily snapshot for this period');
});

test('VAT-inclusive Sales Price and its period mean render and export without Average price or shifted cells', async t => {
  const page = await openPage(t);
  const pricedReport = (date, salesPrice, windowDays = 14) => {
    const data = report(5, date, [], windowDays);
    data.groups[0].columns.push(
      {key: 'stock', label: 'Stock', type: 'integer'},
      {key: 'orders', label: 'Ordered units', type: 'integer'},
      {key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'},
      {key: 'clicks', label: 'Clicks', type: 'integer'},
      {key: 'salesPrice', label: 'Sales Price (incl. VAT)', type: 'decimal'},
      {key: 'conversion', label: 'Conv.', type: 'percent'},
      {key: 'performance', label: 'Perform.', type: 'text'},
      {key: 'reviews', label: 'Reviews received', type: 'integer'},
      {key: 'rating', label: 'Average rating', type: 'decimal'},
      lifetimeReviewColumn);
    data.rows[0].visitsStatus = 'available';
    Object.assign(data.rows[0].values, {stock: 7, orders: 3, totalSales: 600, gmv: 726, clicks: 20,
      salesPrice, conversion: 0.25, performance: 'HOT', reviews: 4, rating: 4.5,
      lifetimeReviews: {count: 120, averageRating: 4.75},
      averagePrice: 7777.77});
    return data;
  };
  await page.respond(0, pricedReport('2026-09-07', 199.99));
  const headers = page.byId('Head').children[1].children;
  assert.deepEqual(headers.slice(0, 10).map(cell => cell.textContent),
    ['Stock', 'Ordered units', 'Total Sales (excl. VAT)', 'Clicks', 'Sales Price (incl. VAT)', 'Conv.', 'Perform.', 'Reviews received',
      'Average rating', 'Lifetime reviews']);
  assert.equal(page.byId('Head').children[0].children[1].colSpan, 10);
  assert.equal(page.byId('Table').querySelectorAll('colgroup')[0].children.length, 11);
  const row = page.byId('Body').children[0];
  assert.equal(row.cells[5].textContent, '199.99');
  assert.equal(row.cells[10].textContent, '120 reviews · 4.75 ★');
  assert.equal(row.cells.length, 13);
  assert.doesNotMatch(page.byId('Head').textContent, /Average price/);
  assert.doesNotMatch(row.textContent, /7,777/);
  assert.doesNotMatch(row.textContent, /726/, 'Legacy gross GMV must not replace the net total');
  page.byId('DownloadCsv').click();
  const header = 'Stock,Ordered units,Total Sales (excl. VAT),Clicks,Sales Price (incl. VAT),Conv.,Perform.,Reviews received,Average rating,Lifetime reviews,Auto - Clicks,Total - Clicks';
  assert.equal(withoutMetadata(await page.csv()), `\uFEFFPeriod,${header}\r\n07 Sept 2026 - 20 Sept 2026,7,3,600.00,20,199.99,25.00%,HOT,4,4.50,120 reviews · 4.75 ★,5,5`);

  page.periodSelect().value = '30days';
  page.periodSelect().dispatch('change');
  assert.equal(page.requests[1].url.searchParams.get('period'), '30days');
  await page.respond(1, pricedReport('2026-09-01', 193.32, 30));
  assert.equal(page.byId('Body').children[0].cells[5].textContent, '193.32');
  page.byId('DownloadCsv').click();
  assert.equal(withoutMetadata(await page.csv()), `\uFEFFPeriod,${header}\r\n01 Sept 2026 - 30 Sept 2026,7,3,600.00,20,193.32,25.00%,HOT,4,4.50,120 reviews · 4.75 ★,5,5`);
});

test('financial columns expose tax explanations accessibly and export unchanged source amounts with VAT labels', async t => {
  const page = await openPage(t);
  const data = report(5);
  const adGroups = [['total', 'Total'], ['auto', 'Auto'], ['broad', 'Broad'], ['exact', 'Exact'], ['product', 'Product']];
  const descriptions = {
    spend: 'Consumption of Ads credit excluding VAT. The API does not explicitly identify the tax basis.',
    sales: 'Advertising sales reported by eMAG excluding VAT, without additional conversion.',
    cpc: 'Spend excluding VAT divided by Ads clicks.',
    acos: 'Spend / Sales × 100. Both amounts exclude VAT.',
    roas: 'Sales / Spend. Both amounts exclude VAT.'
  };
  const metricColumns = [
    ['spend', 'Spend (excl. VAT)', 'integer'],
    ['sales', 'Sales (excl. VAT)', 'integer'],
    ['cpc', 'CPC (excl. VAT)', 'decimal'],
    ['acos', 'ACOS', 'percent'],
    ['roas', 'ROAS', 'decimal']
  ];
  data.groups = [{key: 'overview', label: 'Product metrics', columns: [
    {key: 'period', label: 'Period', type: 'date'},
    {key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal',
      description: 'Revenue excluding VAT calculated from product orders.'},
    {key: 'salesPrice', label: 'Sales Price (incl. VAT)', type: 'decimal',
      description: 'Mean of daily offer prices, including VAT.'}
  ]}, ...adGroups.map(([key, label]) => ({key, label, columns: metricColumns.map(([metric, label, type]) => ({
    key: `${key}_${metric}`, label, type, description: descriptions[metric]
  }))}))];
  const values = {totalSales: 190, gmv: 229.9, salesPrice: 199.99};
  for (const [group] of adGroups) {
    Object.assign(values, {[`${group}_spend`]: 21, [`${group}_sales`]: 121,
      [`${group}_cpc`]: 1.25, [`${group}_acos`]: 21 / 121, [`${group}_roas`]: 121 / 21});
  }
  data.rows = [performanceRow('2026-09-07', values)];
  await page.respond(0, data);
  const headers = page.byId('Head').children[1].children;
  const cells = page.byId('Body').children[0].cells;
  assert.deepEqual(cells.slice(1, 3).map(cell => cell.textContent), ['190.00', '199.99']);
  assert.equal(headers[0].title, data.groups[0].columns[1].description);
  assert.match(headers[0].getAttribute('aria-label'), /^Total Sales \(excl. VAT\)\./);
  assert.match(cells[2].getAttribute('aria-label'), /^199\.99\. Sales Price \(incl. VAT\)\./);
  for (let groupIndex = 0; groupIndex < adGroups.length; groupIndex++) {
    const firstHeader = 2 + groupIndex * metricColumns.length;
    const firstCell = firstHeader + 1;
    assert.deepEqual(cells.slice(firstCell, firstCell + 5).map(cell => cell.textContent),
      ['21', '121', '1.25', '17.36%', '5.76']);
    metricColumns.forEach(([metric, label], metricIndex) => {
      const header = headers[firstHeader + metricIndex];
      const cell = cells[firstCell + metricIndex];
      assert.equal(header.textContent, label);
      assert.equal(header.title, descriptions[metric]);
      assert.equal(header.getAttribute('aria-label'), `${label}. ${descriptions[metric]}`);
      assert.equal(cell.title, descriptions[metric]);
      assert.equal(cell.getAttribute('aria-label'), `${cell.textContent}. ${label}. ${descriptions[metric]}`);
    });
  }
  page.byId('DownloadCsv').click();
  const csv = await page.csv();
  const [csvHeader, csvRow] = withoutMetadata(csv).split('\r\n');
  assert.equal(csvHeader, '\uFEFFPeriod,Total Sales (excl. VAT),Sales Price (incl. VAT),'
    + adGroups.flatMap(([, group]) => metricColumns.map(([, label]) => `${group} - ${label}`)).join(','));
  assert.equal(csvRow, '07 Sept 2026 - 20 Sept 2026,190.00,199.99,'
    + Array(5).fill('21,121,1.25,17.36%,5.76').join(','));
  assert.doesNotMatch(csv, /GMV|229\.9/, 'Legacy gross GMV remains out of the displayed and exported columns');
  assert.equal(csv.split('\r\n')[0].split(',').length, cells.length + 14,
    'CSV includes fourteen report metadata fields');
});

test('renders and exports all TACOS groups and product shares without clamping or replacing unknown with zero', async t => {
  const page = await openPage(t);
  const data = report(5);
  const shareDescription = 'Data for the selected account. The Clicks window is approximate; values can exceed 100%.';
  data.groups = [{key: 'overview', label: 'Product metrics', columns: [
    {key: 'period', label: 'Period', type: 'date'},
    {key: 'orders', label: 'Ordered units', type: 'integer'},
    {key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'}
  ]}, {key: 'total', label: 'Total', columns: [
    {key: 'total_tacos', label: 'TACOS', type: 'percent'},
    {key: 'total_clicks_share', label: '% Clicks Ads of Total', type: 'percent', description: shareDescription},
    {key: 'total_sales_share', label: '% Sales Ads of Total', type: 'percent'}
  ]}, ...['auto', 'broad', 'exact', 'product'].map(key => ({key, label: key, columns: [
    {key: `${key}_tacos`, label: 'TACOS', type: 'percent'}
  ]}))];
  data.rows = [performanceRow('2026-09-07', {
    orders: 8, totalSales: 1000, total_tacos: 0.05, total_clicks_share: 0.5, total_sales_share: 0.3,
    auto_tacos: 0.01, broad_tacos: 0.02, exact_tacos: 0.005, product_tacos: 0.015
  }), performanceRow('2026-09-21', {
    orders: 2, totalSales: 100, total_tacos: null, total_clicks_share: null, total_sales_share: 1.5,
    auto_tacos: 0, broad_tacos: null, exact_tacos: -0.01, product_tacos: 1.2
  })];
  await page.respond(0, data);
  const rows = page.byId('Body').children;
  assert.deepEqual(rows[0].cells.slice(3).map(cell => cell.textContent),
    ['5.00%', '50.00%', '30.00%', '1.00%', '2.00%', '0.50%', '1.50%']);
  assert.deepEqual(rows[1].cells.slice(3).map(cell => cell.textContent),
    ['—', '—', '150.00%', '0.00%', '—', '-1.00%', '120.00%']);
  assert.equal(rows[0].cells[4].title, shareDescription);
  page.byId('DownloadCsv').click();
  const csvRows = withoutMetadata(await page.csv()).split('\r\n');
  assert.match(csvRows[0], /Total - TACOS,Total - % Clicks Ads of Total,Total - % Sales Ads of Total/);
  assert.equal(csvRows[1], '07 Sept 2026 - 20 Sept 2026,8,"1,000.00",5.00%,50.00%,30.00%,1.00%,2.00%,0.50%,1.50%');
  assert.equal(csvRows[2], '21 Sept 2026 - 04 Oct 2026,2,100.00,—,—,150.00%,0.00%,—,-1.00%,120.00%');
});

test('renders net Total Sales to the cent and refreshes it for the selected period and product', async t => {
  const page = await openPage(t);
  const withNetSales = (amounts, dates, errors = [], windowDays = 14) => {
    const data = report(5, dates[0], errors);
    data.groups[0].columns.push({key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'});
    data.rows = amounts.map((totalSales, index) => performanceRow(dates[index], {
      totalSales, auto_clicks: 5, total_clicks: errors.length ? null : 5
    }, {}, windowDays));
    return data;
  };
  const netSalesCells = () => page.byId('Body').children.map(row => row.children[1].textContent);
  await page.respond(0, withNetSales([1234.56, 0, -42.75], ['2026-09-07', '2026-09-14', '2026-09-21'],
    [classificationError]));
  assert.deepEqual(netSalesCells(), ['1,234.56', '0.00', '-42.75']);
  assert.equal(page.byId('Body').children[0].children[3].textContent, '—');

  page.periodSelect().value = '30days';
  page.periodSelect().dispatch('change');
  assert.equal(page.requests[1].url.searchParams.get('period'), '30days');
  assert.equal(page.byId('Body').textContent, '');
  await page.respond(1, withNetSales([9876.54], ['2026-09-01'], [], 30));
  assert.deepEqual(netSalesCells(), ['9,876.54']);

  page.byId('ProductSelect').value = 'OTHER';
  page.byId('ProductSelect').dispatch('change');
  assert.equal(page.requests[2].url.searchParams.get('productCode'), 'OTHER');
  assert.equal(page.requests[2].url.searchParams.get('period'), '30days');
  assert.equal(page.byId('Body').textContent, '');
  await page.respond(2, withNetSales([0], ['2026-09-01'], [], 30));
  assert.deepEqual(netSalesCells(), ['0.00']);
});

test('renders and exports Ordered units directly after Stock with signed integer units', async t => {
  const page = await openPage(t);
  const data = report(5);
  data.groups[0].columns.push(
    {key: 'stock', label: 'Stock', type: 'integer'},
    {key: 'orders', label: 'Ordered units', type: 'integer'},
    {key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'});
  data.rows = [
    performanceRow('2026-09-07', {stock: 10, orders: 0, totalSales: 9.25, auto_clicks: 5, total_clicks: 5}),
    performanceRow('2026-09-14', {stock: 8, orders: 1234, totalSales: 10, auto_clicks: 5, total_clicks: 5}),
    performanceRow('2026-09-21', {stock: 7, orders: -2, totalSales: null, auto_clicks: 5, total_clicks: 5})
  ];
  await page.respond(0, data);
  const headers = page.byId('Head').children[1].children;
  assert.deepEqual(headers.slice(0, 3).map(cell => cell.textContent), ['Stock', 'Ordered units', 'Total Sales (excl. VAT)']);
  assert.equal(page.byId('Head').children[0].children[1].colSpan, 3);
  const rows = page.byId('Body').children;
  assert.deepEqual(rows.map(row => row.cells[2].textContent), ['0', '1,234', '-2']);
  assert.ok(rows.every(row => row.cells[2].dataset.type === 'integer'));
  page.byId('DownloadCsv').click();
  assert.equal(withoutMetadata(await page.csv()), '\uFEFFPeriod,Stock,Ordered units,Total Sales (excl. VAT),Auto - Clicks,Total - Clicks\r\n'
    + '07 Sept 2026 - 20 Sept 2026,10,0,9.25,5,5\r\n'
    + '14 Sept 2026 - 27 Sept 2026,8,"1,234",10.00,5,5\r\n'
    + '21 Sept 2026 - 04 Oct 2026,7,-2,—,5,5');
});

test('renders ISO calendar dates without time-zone shifts or invalid date rollover', () => {
  assert.equal(format('2026-05-01', 'date'), '01 May 26');
  assert.equal(format('2026-09-04', 'date'), '04 Sep 26');
  for (const value of ['2026-02-30', '2026-13-01', '2026-05-01T00:00:00Z', 'bad']) {
    assert.equal(format(value, 'date'), '—');
  }
});

test('formats explicit date ranges across months, years and leap days with provisional status', () => {
  assert.equal(formatPeriod({startDate: '2026-12-25', endDate: '2027-01-07', provisional: false}),
    '25 Dec 2026 - 07 Jan 2027');
  assert.equal(formatPeriod({startDate: '2024-02-16', endDate: '2024-02-29', provisional: true}),
    '16 Feb 2024 - 29 Feb 2024 (in progress)');
  assert.equal(formatPeriod({startDate: '2026-02-30', endDate: '2026-03-14'}), '—');
  assert.equal(formatPeriod({startDate: '2026-03-14', endDate: '2026-03-01'}), '—');
  assert.equal(formatPeriod(null), '—');
  assert.equal(normalizePerformancePeriod('month'), '30days');
  assert.equal(normalizePerformancePeriod('week'), '14days');
});

test('limits visible rows to the latest 20 unless everything is requested', () => {
  const rows = Array.from({length: 25}, (_, index) => index);
  assert.deepEqual(visiblePerformanceRows(rows, false), rows.slice(5));
  assert.deepEqual(visiblePerformanceRows(rows, true), rows);
  assert.deepEqual(visiblePerformanceRows(rows.slice(0, 3), false), [0, 1, 2]);
});

// Exercise the browser module with just the DOM operations used by this page.
class Element {
  constructor(tag = '') {
    this.tag = tag;
    this.children = [];
    this.dataset = {};
    this.attributes = new Map();
    this.listeners = new Map();
    const classes = new Set();
    this.classList = {add(...names) { names.forEach(name => classes.add(name)); }, contains(name) { return classes.has(name); }};
    this.style = {setProperty() {}};
    this.hidden = false;
    this.disabled = false;
    this.value = '';
    this.text = '';
    this.scrollLeft = 0;
  }

  set textContent(value) {
    this.replaceChildren();
    this.text = String(value);
  }

  get textContent() {
    return this.text + this.children.map(child => child.textContent).join('');
  }

  get cells() {
    return this.children.filter(child => child.tag === 'td' || child.tag === 'th');
  }

  append(...children) {
    children.forEach(child => this.appendChild(child));
  }

  appendChild(child) {
    if (child.tag === 'fragment') {
      [...child.children].forEach(item => this.appendChild(item));
    } else {
      child.remove();
      child.parent = this;
      this.children.push(child);
    }
    return child;
  }

  replaceChildren(...children) {
    this.children.forEach(child => { child.parent = null; });
    this.children = [];
    this.text = '';
    this.append(...children);
  }

  insertBefore(child, reference) {
    child.remove();
    child.parent = this;
    this.children.splice(this.children.indexOf(reference), 0, child);
  }

  remove() {
    if (this.parent) this.parent.children.splice(this.parent.children.indexOf(this), 1);
    this.parent = null;
  }

  setAttribute(name, value) { this.attributes.set(name, String(value)); }
  getAttribute(name) { return this.attributes.get(name) ?? null; }
  removeAttribute(name) { this.attributes.delete(name); }
  getBoundingClientRect() { return {width: this.tag === 'table' ? 1000 : 100}; }

  descendants() {
    return this.children.flatMap(child => [child, ...child.descendants()]);
  }

  querySelectorAll(selector) { return this.descendants().filter(child => child.tag === selector); }

  addEventListener(type, listener) {
    const listeners = this.listeners.get(type) || [];
    listeners.push(listener);
    this.listeners.set(type, listeners);
  }

  contains(node) { return this === node || this.children.some(child => child.contains(node)); }

  removeEventListener(type, listener) {
    this.listeners.set(type, (this.listeners.get(type) || []).filter(item => item !== listener));
  }

  dispatch(type, event = {}) {
    event.target ??= this;
    for (const listener of this.listeners.get(type) || []) listener(event);
    return event;
  }

  click() {
    if (!this.disabled) this.dispatch('click');
  }
}

const vendorId = '2aa401ef-31ad-462a-baa4-993c9e21d006';
const productCode = 'PRODUCT-CODE';
const origin = 'https://example.test';
const classificationError = {
  code: 'INVALID_KEYWORD_MATCH_TYPES', vendorId, campaignId: 12, adsetId: 34,
  reportDate: '2026-09-07', matchTypes: ['broad', 'exact'],
  message: 'Expected one broad or exact match type.'
};

function performanceRow(startDate, values, overrides = {}, windowDays = 14) {
  const end = new Date(`${startDate}T00:00:00Z`);
  end.setUTCDate(end.getUTCDate() + windowDays - 1);
  return {
    period: {startDate, endDate: end.toISOString().slice(0, 10), windowDays, provisional: false},
    values, visitsSnapshotDate: null, visitsCapturedAt: null, visitsStatus: 'missing', visitsReason: '',
    ...overrides
  };
}

function visitReport(rows) {
  const data = report(0);
  data.groups = [{key: 'overview', label: 'Product metrics', columns: [
    {key: 'period', label: 'Period', type: 'date'},
    {key: 'orders', label: 'Ordered units', type: 'integer'},
    {key: 'clicks', label: 'Clicks', type: 'integer'}
  ]}];
  data.rows = rows;
  return data;
}

// Metadata is verified separately; these assertions retain the existing formatted-metric checks.
function withoutMetadata(csv) {
  const escape = value => /[",\r\n]/.test(value) ? `"${value.replaceAll('"', '""')}"` : value;
  return parseCsv(csv).map(row => row.slice(0, -14).map(escape).join(',')).join('\r\n');
}

function parseCsv(csv) {
  const rows = [];
  let row = [], value = '', quoted = false;
  for (let i = 0; i < csv.length; i++) {
    const char = csv[i];
    if (char === '"') {
      if (quoted && csv[i + 1] === '"') { value += '"'; i++; }
      else quoted = !quoted;
    } else if (!quoted && (char === ',' || char === '\r' || char === '\n')) {
      row.push(value);
      value = '';
      if (char !== ',') {
        rows.push(row);
        row = [];
        if (char === '\r' && csv[i + 1] === '\n') i++;
      }
    } else value += char;
  }
  row.push(value);
  rows.push(row);
  return rows;
}

function report(clicks, date = '2026-09-07', errors = [], windowDays = 14) {
  return {
    mock: false,
    product: {name: 'Example product', pnk: 'EXAMPLE-PNK', url: 'https://emag.ro/product'},
    groups: [
      {key: 'overview', label: 'Product metrics', columns: [{key: 'period', label: 'Period', type: 'date'}]},
      {key: 'auto', label: 'Auto', columns: [{key: 'auto_clicks', label: 'Clicks', type: 'integer'}]},
      {key: 'total', label: 'Total', columns: [{key: 'total_clicks', label: 'Clicks', type: 'integer'}]}
    ],
    rows: [performanceRow(date, {auto_clicks: clicks, total_clicks: errors.length ? null : clicks}, {}, windowDays)],
    errors
  };
}

function reviewReport(reviews, errors = [], windowDays = 14) {
  const data = report(5, reviews[0][0], errors);
  data.groups[0].columns.push(
    {key: 'reviews', label: 'Reviews received', type: 'integer'},
    {key: 'rating', label: 'Average rating', type: 'decimal'});
  data.rows = reviews.map(([startDate, count, rating]) => {
    const end = new Date(`${startDate}T00:00:00Z`);
    end.setUTCDate(end.getUTCDate() + windowDays - 1);
    return performanceRow(startDate, {
      reviews: count, rating, auto_clicks: 5, total_clicks: errors.length ? null : 5
    }, {period: {startDate, endDate: end.toISOString().slice(0, 10), windowDays, provisional: false}});
  });
  return data;
}

async function openPage(t, period, requestedProductCode = productCode) {
  const template = await readFile(new URL('../../main/jte/product-performance.jte', import.meta.url), 'utf8');
  const elements = new Map([...template.matchAll(/<([a-z]+)[^>]*\bid="([^"]+)"[^>]*>/g)]
    .map(([markup, tag, id]) => {
      const element = new Element(tag);
      element.hidden = /\bhidden\b/.test(markup);
      element.disabled = /\bdisabled\b/.test(markup);
      return [id, element];
    }));
  const byId = suffix => elements.get(`productPerformance${suffix}`)
    || [...elements.values()].flatMap(element => element.descendants()).find(element => element.id === `productPerformance${suffix}`);
  byId('Table').append(byId('Head'), byId('Body'));
  byId('Errors').append(byId('ErrorSummary'), byId('ErrorList'));
  const originals = new Map(['document', 'window', 'ResizeObserver'].map(key => [key, globalThis[key]]));
  t.after(() => originals.forEach((value, key) => {
    if (value === undefined) delete globalThis[key];
    else globalThis[key] = value;
  }));
  const downloads = [];
  const objectUrls = new Map();
  const revokedUrls = [];
  t.mock.method(URL, 'createObjectURL', blob => {
    const url = `blob:performance-test-${objectUrls.size}`;
    objectUrls.set(url, blob);
    return url;
  });
  t.mock.method(URL, 'revokeObjectURL', url => revokedUrls.push(url));
  const documentEvents = new Element('document');
  globalThis.document = {
    addEventListener: (type, listener) => documentEvents.addEventListener(type, listener),
    removeEventListener: (type, listener) => documentEvents.removeEventListener(type, listener),
    body: new Element('body'),
    getElementById: id => elements.get(id) || null,
    querySelector: () => null,
    createElement: tag => {
      const element = new Element(tag);
      if (tag === 'a') element.addEventListener('click', () => downloads.push({
        fileName: element.download, blob: objectUrls.get(element.href), url: element.href
      }));
      return element;
    },
    createDocumentFragment: () => new Element('fragment'),
    createTextNode: text => Object.assign(new Element('#text'), {text})
  };
  const storage = new Map();
  globalThis.window = {
    localStorage: {getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value)},
    location: new URL(`/private/product-performance?${new URLSearchParams({vendorId,
      productCode: requestedProductCode, ...(period ? {period} : {})})}`, origin),
    history: {replaceState(state, title, url) { window.location = new URL(url, origin); }}
  };
  globalThis.ResizeObserver = class {observe() {} disconnect() {}};
  const requests = [];
  const visitsRequests = [];
  const loggedErrors = [];
  t.mock.method(console, 'error', (...args) => loggedErrors.push(args));
  t.mock.method(globalThis, 'fetch', async url => {
    const parsed = new URL(url, origin);
    if (parsed.pathname === '/app/productPerformanceOptions') {
      return {ok: true, json: async () => ({defaultVendorId: vendorId, vendors: [
        {vendorId, name: 'Example vendor', products: [
          {productCode: requestedProductCode, name: 'Example product'}, {productCode: 'OTHER', name: 'Other product'}
        ]}
      ]})};
    }
    if (parsed.pathname === '/app/productVisits') {
      return new Promise(resolve => visitsRequests.push({
        url: parsed,
        respond: data => resolve({ok: true, json: async () => data}),
        fail: () => resolve({ok: false, status: 500})
      }));
    }
    return new Promise(resolve => requests.push({
      url: parsed,
      respond: data => resolve({ok: true, json: async () => data}),
      fail: () => resolve({ok: false, status: 500})
    }));
  });
  initProductPerformance();
  await setImmediate();
  assert.equal(requests.length, 1);
  return {
    byId, requests, visitsRequests, loggedErrors, template, downloads, revokedUrls,
    dispatch: (type, event) => documentEvents.dispatch(type, event),
    periodSelect() {
      return byId('Head').descendants().find(element => element.getAttribute('aria-label') === 'Performance period');
    },
    showEverything() {
      return byId('Head').descendants().find(element => element.tag === 'input' && element.type === 'checkbox');
    },
    async csv(index = downloads.length - 1) {
      return Buffer.from(await downloads[index].blob.arrayBuffer()).toString('utf8');
    },
    async respond(index, data) {
      requests[index].respond(data);
      await setImmediate();
    },
    async respondVisits(index, data) {
      visitsRequests[index].respond(data);
      await setImmediate();
    }
  };
}

test('CSV downloads align flat grouped headers with the displayed formatted cells', async t => {
  const page = await openPage(t);
  const data = report(25, '2026-09-07', [classificationError]);
  data.groups[0].columns.push(
    {key: 'stock', label: 'Stock', type: 'integer'},
    {key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'},
    {key: 'conversion', label: 'Conv.', type: 'percent'},
    {key: 'performance', label: 'Perform.', type: 'text'},
    {key: 'rating', label: 'Average rating', type: 'decimal'});
  Object.assign(data.rows[0].values, {
    stock: '???', totalSales: 1234.56, conversion: 0.0267, performance: 'Șură, "SUPER HOT"', rating: null
  });
  await page.respond(0, data);
  assert.equal(page.byId('DownloadCsv').disabled, false, 'Partial reports remain exportable');
  page.byId('DownloadCsv').click();
  assert.equal(page.downloads.length, 1);
  assert.equal(withoutMetadata(await page.csv()), '\uFEFFPeriod,Stock,Total Sales (excl. VAT),Conv.,Perform.,Average rating,Auto - Clicks,Total - Clicks\r\n'
    + '07 Sept 2026 - 20 Sept 2026,???,"1,234.56",2.67%,"Șură, ""SUPER HOT""",—,25,—');
  assert.equal(page.downloads[0].blob.type, 'text/csv;charset=utf-8;');
  assert.deepEqual(page.revokedUrls, [page.downloads[0].url]);
  assert.equal(document.body.children.length, 0, 'Temporary download anchor is removed');
});

test('review cells and CSV distinguish counts, unrated periods, and unavailable fetch data', async t => {
  const page = await openPage(t);
  await page.respond(0, reviewReport([
    ['2026-09-07', 3, 4.6666666667],
    ['2026-09-21', 0, null],
    ['2026-10-05', null, null],
    ['2026-10-19', 2, null]
  ], [classificationError]));
  const cells = page.byId('Body').children.map(row => row.cells.slice(1, 3).map(cell => cell.textContent));
  assert.deepEqual(cells, [['3', '4.67'], ['0', '—'], ['—', '—'], ['2', '—']]);
  assert.equal(page.byId('Errors').hidden, false);
  assert.equal(page.byId('Body').children[0].cells[4].textContent, '—');
  page.byId('DownloadCsv').click();
  assert.equal(withoutMetadata(await page.csv()), '\uFEFFPeriod,Reviews received,Average rating,Auto - Clicks,Total - Clicks\r\n'
    + '07 Sept 2026 - 20 Sept 2026,3,4.67,5,—\r\n'
    + '21 Sept 2026 - 04 Oct 2026,0,—,5,—\r\n'
    + '05 Oct 2026 - 18 Oct 2026,—,—,5,—\r\n'
    + '19 Oct 2026 - 01 Nov 2026,2,—,5,—');
});

test('review metrics refresh for 14/30-day and product changes while ignoring stale responses', async t => {
  const page = await openPage(t);
  await page.respond(0, reviewReport([['2026-09-07', 3, 4]]));
  const reviewCells = () => page.byId('Body').children[0].cells.slice(1, 3).map(cell => cell.textContent);
  assert.deepEqual(reviewCells(), ['3', '4.00']);

  page.periodSelect().value = '30days';
  page.periodSelect().dispatch('change');
  assert.equal(page.requests[1].url.searchParams.get('period'), '30days');
  assert.equal(page.byId('Body').textContent, '');
  await page.respond(1, reviewReport([['2026-09-01', 12, 4.75]], [], 30));
  assert.deepEqual(reviewCells(), ['12', '4.75']);
  page.byId('DownloadCsv').click();
  assert.equal(withoutMetadata(await page.csv()), '\uFEFFPeriod,Reviews received,Average rating,Auto - Clicks,Total - Clicks\r\n'
    + '01 Sept 2026 - 30 Sept 2026,12,4.75,5,5');
  const csv = parseCsv(await page.csv());
  assert.equal(csv[1][csv[0].indexOf('Window days')], '30');

  page.periodSelect().value = '14days';
  page.periodSelect().dispatch('change');
  page.byId('ProductSelect').value = 'OTHER';
  page.byId('ProductSelect').dispatch('change');
  assert.equal(page.requests[3].url.searchParams.get('productCode'), 'OTHER');
  assert.equal(page.requests[3].url.searchParams.get('period'), '14days');
  assert.equal(page.byId('Body').textContent, '');
  await page.respond(3, reviewReport([['2026-09-07', 0, null]]));
  await page.respond(2, reviewReport([['2026-09-07', 999, 1]]));
  assert.deepEqual(reviewCells(), ['0', '—']);
});

test('Clicks renders without advertising data or a separate widget/request and preserves zero', async t => {
  const page = await openPage(t);
  assert.equal(page.visitsRequests.length, 0);
  assert.equal(page.byId('Visits'), undefined);
  assert.doesNotMatch(page.template, /productPerformanceVisits/);
  await page.respond(0, visitReport([performanceRow('2026-10-22', {orders: 3, clicks: 0}, {
    visitsStatus: 'available', visitsSnapshotDate: '2026-11-05',
    visitsCapturedAt: '2026-11-04T22:30:00Z'
  })]));
  const cells = page.byId('Body').children[0].cells;
  assert.equal(cells[2].textContent, '0');
  assert.match(cells[2].title, /paid and organic/);
  assert.match(cells[2].title, /Rolling 14-day counter/);
  assert.match(cells[2].title, /window is approximate/);
  assert.match(cells[2].title, /05 Nov 2026, 00:30 \(Romania\)/);
  assert.match(cells[2].getAttribute('aria-label'), /^0\./);
  assert.equal(page.byId('DownloadCsv').disabled, false);
});

test('missing and ambiguous capture periods remain visible without borrowing visits from another row', async t => {
  const page = await openPage(t);
  await page.respond(0, visitReport([
    performanceRow('2026-09-01', {orders: 2, clicks: 123}, {visitsStatus: 'available'}),
    performanceRow('2026-09-15', {orders: 4, clicks: null}, {
      visitsStatus: 'missing', visitsReason: 'No successful collection for the scheduled date.'
    }),
    performanceRow('2026-10-01', {orders: 1, clicks: null}, {visitsStatus: 'ambiguous'})
  ]));
  const rows = page.byId('Body').children;
  assert.deepEqual(rows.map(row => row.cells[2].textContent), ['123', '—', '???']);
  assert.deepEqual(rows.map(row => row.cells[1].textContent), ['2', '4', '1']);
  assert.match(rows[1].cells[2].title, /unknown, not zero/);
  assert.match(rows[1].cells[2].title, /No successful collection/);
  assert.match(rows[1].cells[2].title, /Captured: unavailable/);
  assert.match(rows[2].cells[2].title, /Multiple matching offers/);
});

test('a missing sale amount keeps its unit count and explains the missing amount in the table and CSV', async t => {
  const page = await openPage(t);
  const reason = {quality: 'partial', source: 'eMAG sales events', method: 'A seller voucher amount is unavailable.'};
  const data = visitReport([performanceRow('2026-09-21', {orders: -1, totalSales: null}, {
    cellProvenance: {totalSales: reason}
  })]);
  data.groups[0].columns.push({key: 'totalSales', label: 'Total Sales (excl. VAT)', type: 'decimal'});
  await page.respond(0, data);
  const cells = page.byId('Body').children[0].cells;
  assert.equal(cells[1].textContent, '-1');
  assert.equal(cells.at(-1).textContent, '—');
  assert.match(cells.at(-1).getAttribute('aria-label'), /Incomplete eMAG sales data.*seller voucher/);
  page.byId('DownloadCsv').click();
  const [headers, fields] = parseCsv(await page.csv());
  assert.deepEqual(JSON.parse(fields[headers.indexOf('Cell provenance')]).totalSales, reason);
});

test('in-progress dates, measured zeroes, unavailable metrics and partial Ads coverage survive CSV export', async t => {
  const page = await openPage(t);
  const visitsReason = 'eMAG supplies rolling 14- and 30-day visits only. This row shows the current period through today.';
  const performanceReason = 'eMAG supplies a rolling 30-day classification.';
  const coverage = {quality: 'partial', source: 'Native eMAG daily reports', sourceDate: '2026-11-25',
    sourceWindowDays: 11, method: 'Saved daily Ads report dates: 10/11.'};
  const reviewFetchedAt = '2026-11-26T18:30:00Z';
  const row = performanceRow('2026-11-16', {
    orders: 7, reviews: 2, rating: 4.5, auto_clicks: 0, lifetimeReviews: {count: 120, averageRating: 4.75}
  }, {
    period: {startDate: '2026-11-16', endDate: '2026-11-26', windowDays: 11, provisional: true},
    visitsReason, performanceStatus: 'missing', performanceReason, reviewFetchedAt, cellProvenance: {auto_clicks: coverage}
  });
  const data = visitReport([row]);
  data.groups[0].columns.push(
    {key: 'conversion', label: 'Conv.', type: 'percent'}, {key: 'performance', label: 'Perform.', type: 'text'},
    {key: 'reviews', label: 'Reviews received', type: 'integer'}, {key: 'rating', label: 'Average rating', type: 'decimal'},
    lifetimeReviewColumn);
  data.groups.push({key: 'total', label: 'Total', columns: [
    {key: 'total_clicks_share', label: 'Ads click share', type: 'percent'},
    {key: 'total_sales_share', label: 'Ads sales share', type: 'percent'},
    {key: 'total_tacos', label: 'TACOS', type: 'percent'}
  ]}, {key: 'auto', label: 'Auto', columns: [{key: 'auto_clicks', label: 'Clicks', type: 'integer'}]});
  await page.respond(0, data);
  const cells = page.byId('Body').children[0].cells;
  const periodLabel = '16 Nov 2026 - 26 Nov 2026 (in progress)';
  assert.deepEqual(cells.map(cell => cell.textContent),
    [periodLabel, '7', '—', '—', '—', '2', '4.50', '120 reviews · 4.75 ★', '—', '—', '—', '0']);
  for (const index of [5, 6, 7]) {
    assert.match(cells[index].title, /Review data as of 26 Nov 2026,? 20:30 \(Romania\)/);
    assert.ok(cells[index].getAttribute('aria-label').includes(cells[index].title));
  }
  for (const index of [2, 3, 8]) {
    assert.ok(cells[index].title.includes(periodLabel));
    assert.ok(cells[index].getAttribute('aria-label').includes(visitsReason));
    assert.doesNotMatch(cells[index].title, /rolling 11-day|Captured:/i);
  }
  assert.ok(cells[4].getAttribute('aria-label').includes(performanceReason));
  for (const index of [9, 10]) assert.match(cells[index].title, /reports for every date/);
  assert.match(cells[11].getAttribute('aria-label'), /Saved daily Ads report dates: 10\/11/);
  assert.match(page.byId('Status').textContent, /latest saved Ads report .*25 Nov 2026/i);
  page.byId('DownloadCsv').click();
  const [headers, fields] = parseCsv(await page.csv());
  assert.deepEqual(fields.slice(0, cells.length), cells.map(cell => cell.textContent));
  assert.deepEqual(fields.slice(cells.length, -1), ['2026-11-16', '2026-11-26', '11', 'true',
    '', '', 'missing', visitsReason, '', 'missing', performanceReason, '', reviewFetchedAt]);
  assert.deepEqual(JSON.parse(fields[headers.indexOf('Cell provenance')]), {auto_clicks: coverage});
});

test('product conversion and historical hotness render independently and export for both report windows', async t => {
  for (const windowDays of [14, 30]) {
    await t.test(`${windowDays} days`, async t => {
      const page = await openPage(t, `${windowDays}days`);
      const endDate = windowDays === 14 ? '2026-10-14' : '2026-10-30';
      const row = (values, overrides = {}) => performanceRow('2026-10-01', values, {
        period: {startDate: '2026-10-01', endDate, windowDays, provisional: false},
        visitsStatus: 'available', visitsSnapshotDate: endDate,
        visitsCapturedAt: `${endDate}T20:00:00Z`,
        performanceStatus: 'available', performanceSnapshotDate: endDate,
        performanceReason: null, performanceType: 'super_hot', ...overrides
      });
      const unknownLabel = '<img src=x onerror=alert(1)>, "New hotness"';
      const data = visitReport([
        row({orders: 25, clicks: 1000, conversion: 0.025, performance: 'Super Hot'}),
        row({orders: 0, clicks: 100, conversion: 0, performance: null}, {
          performanceStatus: 'missing', performanceSnapshotDate: null,
          performanceReason: 'No snapshot for the closing date.', performanceType: null
        }),
        row({orders: 3, clicks: 0, conversion: null, performance: '???'}, {
          performanceStatus: 'ambiguous', performanceReason: 'Multiple offers, no unique candidate.',
          performanceType: null
        }),
        row({orders: 3, clicks: 2, conversion: 1.5, performance: unknownLabel}, {
          performanceType: 'future_type'
        }),
        row({orders: 3, clicks: null, conversion: null, performance: 'Super Cold'}, {
          visitsStatus: 'missing', visitsSnapshotDate: null, visitsCapturedAt: null,
          performanceType: 'super_cold'
        }),
        row({orders: 3, clicks: null, conversion: null, performance: 'Cold'}, {
          visitsStatus: 'ambiguous', visitsReason: 'Multiple matching offers.', performanceType: 'cold'
        })
      ]);
      const conversionDescription = 'Ordered units / Clicks × 100. Storned units are deducted on the storno date.';
      data.groups[0].columns.push(
        {key: 'conversion', label: 'Conv.', type: 'percent', description: conversionDescription},
        {key: 'performance', label: 'Perform.', type: 'text'});
      await page.respond(0, data);
      const rows = page.byId('Body').children;
      assert.deepEqual(rows.map(row => row.cells[3].textContent), ['2.50%', '0.00%', '—', '150.00%', '—', '—']);
      assert.deepEqual(rows.map(row => row.cells[4].textContent), ['Super Hot', '—', '???', unknownLabel, 'Super Cold', 'Cold']);
      assert.match(rows[0].cells[3].title, /Ordered units \/ Clicks × 100/);
      assert.match(rows[0].cells[3].title, new RegExp(`Rolling ${windowDays}-day counter`));
      assert.match(rows[0].cells[3].title, /window is approximate/);
      assert.match(rows[0].cells[3].getAttribute('aria-label'), /^2\.50%\. Conv\./);
      assert.doesNotMatch(rows[1].cells[3].title, /Conversion is unavailable/);
      assert.match(rows[2].cells[3].title, /positive number of Clicks/);
      assert.match(rows[4].cells[3].title, /Clicks could not be determined/);
      assert.match(rows[5].cells[3].title, /Multiple matching offers/);
      assert.match(rows[0].cells[4].title, /eMAG 30-day classification/);
      assert.match(rows[0].cells[4].title, /including for 14-day rows/);
      assert.match(rows[0].cells[4].title, new RegExp(`Snapshot: ${endDate}`));
      assert.match(rows[1].cells[4].title, /No snapshot for the closing date/);
      assert.match(rows[1].cells[4].title, /Snapshot: unavailable/);
      assert.match(rows[2].cells[4].getAttribute('aria-label'), /^\?\?\?\. Perform\. Multiple matching offers/);
      assert.equal(rows[3].cells[4].children.length, 0, 'Unknown labels must be rendered as text, never HTML');
      assert.match(rows[3].cells[4].title, /Type: future_type/);
      assert.match(rows[4].cells[4].title, new RegExp(`Snapshot: ${endDate}`));
      assert.doesNotMatch(rows[4].cells[4].title, /unavailable|visits|Captured/,
        'Historical hotness remains usable without visits provenance');
      assert.equal(page.visitsRequests.length, 0);
      assert.equal(page.byId('Head').children[1].children[2].title, conversionDescription);

      page.byId('DownloadCsv').click();
      const csv = await page.csv();
      const lines = csv.split('\r\n');
      assert.equal(lines[0], '\uFEFFPeriod,Ordered units,Clicks,Conv.,Perform.,Period start,Period end,Window days,Provisional,Visits snapshot date,Visits captured at,Visits status,Visits reason,Performance snapshot date,Performance status,Performance reason,Performance type,Reviews fetched at,Cell provenance');
      assert.match(lines[1], /,25,"1,000",2\.50%,Super Hot,/);
      assert.match(lines[1], new RegExp(`,${endDate},available,,super_hot,,\\{\\}$`));
      assert.match(lines[2], /,0,100,0\.00%,—,/);
      assert.match(lines[3], /,3,0,—,\?\?\?,/);
      assert.match(lines[3], /,ambiguous,"Multiple offers, no unique candidate\.",,,\{\}$/);
      assert.match(lines[4], /,3,2,150\.00%,"<img src=x onerror=alert\(1\)>, ""New hotness""",/);
      assert.match(lines[5], /,3,—,—,Super Cold,/);
      assert.match(lines[5], new RegExp(`,${endDate},available,,super_cold,,\\{\\}$`));
    });
  }
});

test('campaign ratings retain their source and separate capture dates from dashboard visits', async t => {
  const page = await openPage(t);
  const observed = {quality: 'observed', source: 'eMAG campaign API', sourceDate: '2026-11-15',
    sourceWindowDays: null, method: 'Observed on the closing date.'};
  const late = {...observed, quality: 'estimated', sourceDate: '2026-11-30',
    method: 'Captured one day after the missed close.'};
  const data = visitReport([
    performanceRow('2026-11-02', {clicks: null, performance: 'Super Hot'}, {
      visitsStatus: 'missing', performanceSnapshotDate: observed.sourceDate, performanceStatus: 'available',
      performanceType: 'super_hot', cellProvenance: {performance: observed}
    }),
    performanceRow('2026-11-16', {clicks: 100, performance: 'Hot'}, {
      visitsStatus: 'available', visitsSnapshotDate: '2026-11-29', visitsCapturedAt: '2026-11-29T19:00:00Z',
      performanceSnapshotDate: late.sourceDate, performanceStatus: 'estimated',
      performanceType: 'hot', cellProvenance: {performance: late}
    })
  ]);
  data.groups[0].columns.push({key: 'performance', label: 'Perform.', type: 'text'});
  await page.respond(0, data);
  const [first, second] = page.byId('Body').children;
  assert.equal(first.cells[2].textContent, '—');
  assert.equal(first.cells[3].textContent, 'Super Hot');
  assert.equal(first.cells[3].dataset.captureLabel, undefined);
  assert.equal(first.cells[3].classList.contains('pp-estimated'), false);
  assert.equal(first.cells[3].classList.contains('pp-partial'), false);
  assert.match(first.cells[3].title, /eMAG campaign API.*2026-11-15/);
  assert.match(first.cells[3].getAttribute('aria-label'), /eMAG campaign API/);
  assert.equal(second.cells[2].dataset.captureLabel, undefined);
  assert.match(second.cells[2].title, /dashboard.*2026-11-29/);
  assert.equal(second.cells[3].dataset.captureLabel, 'Estimated · captured 30 Nov');
  assert.match(second.cells[3].title, /eMAG campaign API.*2026-11-30/);
  for (const row of [first, second]) assert.doesNotMatch(row.cells[3].title, /30-day|30 days/);

  page.byId('DownloadCsv').click();
  const [headers, exact, estimated] = parseCsv(await page.csv());
  assert.deepEqual(JSON.parse(exact.at(-1)).performance, observed);
  assert.deepEqual(JSON.parse(estimated.at(-1)).performance, late);
  assert.equal(estimated[headers.indexOf('Performance reason')], 'Estimated · captured 30 Nov');
});

test('mixed provenance colors only estimated cells and keeps full source evidence in tooltips and CSV', async t => {
  const page = await openPage(t);
  assert.equal(page.byId('InfoText').hidden, true);
  assert.equal(page.byId('Info').disabled, false);
  const sheetSource = {
    quality: 'estimated', source: 'Google Sheets', sourceDate: '2026-05-15', sourceWindowDays: 30,
    method: 'Historical value scaled to 14 days, with "rounding". <img src=x onerror=alert(1)>',
    sourceUrl: 'https://docs.google.com/spreadsheets/d/example/edit#gid=12'
  };
  const cellProvenance = {
    clicks: sheetSource,
    conversion: {...sheetSource, method: 'Orders / Clicks. Orders: native; Clicks: 15 May historical estimate.'},
    performance: {...sheetSource, method: 'Closest earlier classification; no interpolation.'},
    auto_clicks: {quality: 'partial', source: 'native', sourceDate: '2026-05-14', sourceWindowDays: 2,
      method: 'Only 2 of 14 report days have collected Ads data.', sourceUrl: null},
    salesPrice: {quality: 'unrecognized <script>', source: 'unknown', method: '<script>alert(1)</script>'}
  };
  const data = report(5);
  data.groups[0].columns.push(
    {key: 'orders', label: 'Ordered units', type: 'integer'},
    {key: 'clicks', label: 'Clicks', type: 'integer'},
    {key: 'conversion', label: 'Conv.', type: 'percent', description: 'Units / Clicks × 100.'},
    {key: 'performance', label: 'Perform.', type: 'text'},
    {key: 'salesPrice', label: 'Sales Price', type: 'decimal'});
  data.rows = [performanceRow('2026-05-04', {
    orders: 25, clicks: 1000, conversion: 0.025, performance: 'SUPER HOT', salesPrice: 199.99,
    auto_clicks: 5, total_clicks: null
  }, {visitsStatus: 'estimated', visitsSnapshotDate: '2026-05-15', visitsCapturedAt: null,
    performanceStatus: 'estimated', performanceSnapshotDate: '2026-05-15', cellProvenance}),
  performanceRow('2026-05-18', {
    orders: 0, clicks: 0, conversion: null, performance: 'Cold', salesPrice: 0,
    auto_clicks: 0, total_clicks: 0
  }, {visitsStatus: 'available', visitsSnapshotDate: '2026-05-31', visitsCapturedAt: '2026-05-31T21:00:00Z',
    performanceStatus: 'available', performanceSnapshotDate: '2026-05-31', cellProvenance: {}})];
  await page.respond(0, data);
  const [estimated, native] = page.byId('Body').children;
  assert.match(page.byId('InfoText').textContent, /Estimated history — yellow cells/);
  assert.doesNotMatch(page.template, /EstimatedLegend|PartialLegend/);
  assert.deepEqual(estimated.cells.map(cell => cell.classList.contains('pp-estimated')),
    [false, false, true, true, true, false, false, false]);
  assert.equal(estimated.cells[6].classList.contains('pp-partial'), true);
  assert.equal(estimated.cells[6].textContent, '5', 'The partial marker must not change the numeric value or CSV');
  assert.match(estimated.cells[6].title, /Partial data.*does not cover the complete report window/);
  assert.match(estimated.cells[6].title, /Only 2 of 14/);
  assert.match(estimated.cells[2].title, /Estimated history/);
  assert.match(estimated.cells[2].title, /Source: Google Sheets/);
  assert.match(estimated.cells[2].title, /Source date: 2026-05-15/);
  assert.match(estimated.cells[2].title, /Source window: 30 days/);
  assert.match(estimated.cells[2].title, /source window may differ/);
  assert.doesNotMatch(estimated.cells[2].title, /Captured:|Visits are unavailable|Rolling 14-day counter/);
  assert.match(estimated.cells[3].title, /Units \/ Clicks × 100/);
  assert.match(estimated.cells[3].title, /Clicks input: Estimated history/);
  assert.match(estimated.cells[4].title, /observed on 2026-05-15, which may differ/);
  assert.match(estimated.cells[2].getAttribute('aria-label'), /1,000\. Clicks\. Estimated total eMAG visits/);
  for (const cell of estimated.cells) assert.equal(cell.children.length, 0, 'Untrusted provenance remains plain text');
  assert.equal(native.cells.some(cell => cell.classList.contains('pp-estimated') || cell.classList.contains('pp-partial')), false,
    'Old dates and real zero values alone must never mark native data estimated');
  assert.match(native.cells[2].title, /Captured:/);

  page.byId('DownloadCsv').click();
  const csv = parseCsv(await page.csv());
  assert.equal(csv[0].at(-1), 'Cell provenance');
  assert.equal(csv[0].length, estimated.cells.length + 14);
  assert.deepEqual(JSON.parse(csv[1].at(-1)), cellProvenance);
  assert.deepEqual(JSON.parse(csv[2].at(-1)), {});
  assert.equal(csv[1][6], '5');
  assert.equal(csv[1][3], '2.50%');
  assert.equal(csv[2][3], '—');
  assert.equal(withoutMetadata(await page.csv()).split('\r\n').length, 3);

  page.periodSelect().value = '30days';
  page.periodSelect().dispatch('change');
  assert.equal(page.byId('InfoText').hidden, true, 'Open help dismisses while another report loads');
  assert.equal(page.byId('Info').disabled, false);
  const nativeOnly = report(0, '2026-09-01', [], 30);
  await page.respond(1, nativeOnly);
  assert.equal(page.byId('InfoText').hidden, true);
  assert.equal(page.byId('Info').disabled, false);
});

test('next-day observations show their capture date on direct and derived values and keep CSV metrics numeric', async t => {
  const page = await openPage(t);
  const snapshot = {
    quality: 'estimated', source: 'eMAG offers snapshot', sourceDate: '2026-11-16', sourceWindowDays: 14,
    method: 'Rolling visits observed one day after the scheduled close.'
  };
  const cellProvenance = {
    clicks: snapshot,
    performance: {...snapshot, sourceWindowDays: 30, method: '30-day classification observed one day after close.'},
    conversion: {...snapshot, method: 'Period Orders divided by next-day Clicks.'},
    total_clicks_share: {...snapshot, method: 'Estimated Ads clicks divided by next-day Clicks.',
      details: 'Ads clicks came from Google Sheets on 2026-11-13.'}
  };
  const data = visitReport([performanceRow('2026-11-02',
    {orders: 3, clicks: 100, conversion: 0.03, performance: 'Hot', total_clicks_share: 0.42},
    {visitsStatus: 'estimated', visitsSnapshotDate: snapshot.sourceDate, visitsCapturedAt: '2026-11-16T13:05:00Z',
      visitsReason: 'Closing-day snapshot missing.', performanceStatus: 'estimated',
      performanceSnapshotDate: snapshot.sourceDate, performanceType: 'hot', cellProvenance})]);
  data.groups[0].columns.push(
    {key: 'conversion', label: 'Conv.', type: 'percent'},
    {key: 'performance', label: 'Perform.', type: 'text'});
  data.groups.push({key: 'total', label: 'Total', columns: [
    {key: 'total_clicks_share', label: 'Ads click share', type: 'percent'}
  ]});
  await page.respond(0, data);
  const [period, orders, clicks, conversion, performance, share] = page.byId('Body').children[0].cells;
  const label = 'Estimated · captured 16 Nov';
  assert.equal(period.textContent, '02 Nov 2026 - 15 Nov 2026');
  assert.equal(orders.dataset.captureLabel, undefined);
  for (const cell of [clicks, conversion, performance, share]) {
    assert.equal(cell.dataset.captureLabel, label);
    assert.ok(cell.getAttribute('aria-label').includes(label));
  }
  assert.match(clicks.title, /16 Nov 2026, 15:05 \(Romania\)/);
  assert.match(performance.title, /30-day classification observed on 2026-11-16/);
  assert.match(performance.title, /Type: hot/);
  assert.match(share.title, /Google Sheets on 2026-11-13/);

  page.byId('DownloadCsv').click();
  const [headers, values] = parseCsv(await page.csv());
  assert.deepEqual(values.slice(1, 6), ['3', '100', '3.00%', 'Hot', '42.00%']);
  assert.equal(values[headers.indexOf('Visits reason')], label + '. Closing-day snapshot missing.');
  assert.equal(values[headers.indexOf('Performance reason')], label);
  assert.equal(values[headers.indexOf('Visits captured at')], '2026-11-16T13:05:00Z');
  assert.equal(values[headers.indexOf('Performance snapshot date')], '2026-11-16');
  assert.deepEqual(JSON.parse(values.at(-1)), cellProvenance);
});

test('report help remains discoverable when older estimated rows are initially hidden', async t => {
  const page = await openPage(t);
  const data = report(5);
  data.rows = Array.from({length: 21}, (_, index) => performanceRow('2026-05-01', {auto_clicks: 5, total_clicks: 5}, {
    cellProvenance: index === 0 ? {auto_clicks: {quality: 'estimated', source: 'Google Sheets',
      sourceDate: '2026-05-01', sourceWindowDays: 30, method: 'Estimated from a source snapshot.', sourceUrl: null}} : {}
  }));
  await page.respond(0, data);
  assert.equal(page.byId('Body').children.length, 20);
  assert.equal(page.byId('Info').disabled, false);
  assert.match(page.byId('InfoText').textContent, /Estimated history — yellow cells/);
  assert.equal(page.byId('Body').children.some(row => row.cells.some(cell => cell.classList.contains('pp-estimated'))), false);
  page.showEverything().checked = true;
  page.showEverything().dispatch('change');
  assert.equal(page.byId('Body').children[0].cells[1].classList.contains('pp-estimated'), true);
});

test('permanent English report help explains estimates and provisional timing independently through loading, errors and empty reports', async t => {
  const page = await openPage(t);
  const button = page.byId('Info');
  const wrap = page.byId('InfoWrap');
  const tooltip = page.byId('InfoText');
  assert.equal(button.getAttribute('aria-label'), 'About report periods and data quality');
  assert.equal(button.getAttribute('aria-describedby'), tooltip.id);
  assert.equal(tooltip.getAttribute('role'), 'tooltip');
  assert.equal(page.byId('InfoHost').children[0], wrap);
  assert.equal(page.byId('Table').descendants().includes(wrap), false, 'Help stays outside scrolling cells and CSV');
  assert.equal(button.disabled, false);
  assert.equal(tooltip.hidden, true);
  for (const explanation of ['Product reviews', 'published for the selected product variant', 'Lifetime reviews', 'latest stored rating',
    'Each star rating', 'Estimated history — yellow cells', '14/30', 'keep their source values', 'Partial data — ◐',
    'Missing values (—)', 'In-progress period', 'day after the last close through today in Romania',
    'recorded data', 'rolling counters', 'the closed row covers the 30 days ending at month-end']) {
    assert.ok(tooltip.textContent.includes(explanation), explanation);
  }
  assert.doesNotMatch(tooltip.textContent, /Istoric|parțiale|TVA|celulele/);
  wrap.dispatch('pointerenter', {pointerType: 'touch'});
  assert.equal(tooltip.hidden, true);
  button.dispatch('focus');
  button.dispatch('click');
  assert.equal(tooltip.hidden, false);
  button.dispatch('click');
  assert.equal(tooltip.hidden, true);
  button.dispatch('click');
  page.dispatch('keydown', {key: 'Escape'});
  assert.equal(tooltip.hidden, true);
  button.dispatch('blur');
  button.dispatch('focus');
  assert.equal(tooltip.hidden, false);
  page.requests[0].fail();
  await setImmediate();
  assert.equal(page.byId('Info'), button, 'Failure does not replace or disable the help control');
  assert.equal(button.disabled, false);
  page.byId('Retry').click();
  await page.respond(1, {...report(0), rows: []});
  assert.equal(page.byId('Info'), button);
  button.dispatch('click');
  assert.equal(tooltip.hidden, false, 'Empty reports still have useful help');
  page.dispatch('pointerdown', {target: page.byId('Status')});
  assert.equal(tooltip.hidden, true);
});

test('estimated backgrounds override row hover without weakening sticky positioning or tinting native partial cells', async () => {
  const css = await readFile(new URL('../../main/resources/static/styles.css', import.meta.url), 'utf8');
  const estimatedRule = '.pp-table tbody .pp-estimated,\n.pp-table tbody tr:hover > .pp-estimated';
  assert.ok(css.indexOf(estimatedRule) > css.indexOf('.pp-table tbody tr:hover > *'));
  assert.match(css, /\.pp-table tbody \.pp-estimated,\s*\.pp-table tbody tr:hover > \.pp-estimated\s*\{[^}]*background: var\(--estimated-bg\);[^}]*color: var\(--estimated-text\);/);
  for (const declaration of ['--estimated-bg: #fff6cc', '--estimated-text: #483b13',
    '--estimated-bg: #3b321e', '--estimated-text: #f7df98']) assert.ok(css.includes(declaration), declaration);
  assert.match(css, /\.pp-table \.pp-week\s*\{[^}]*position: sticky;/);
  assert.match(css, /\[data-capture-label\]::after\s*\{[^}]*content: attr\(data-capture-label\)/);
  const partialRule = css.match(/\.pp-table tbody \.pp-partial::after\s*\{([^}]*)\}/)?.[1];
  assert.match(partialRule, /content: " ◐"/);
  assert.doesNotMatch(partialRule, /background/);
});

test('malformed period metadata fails safely without enabling export', async t => {
  const page = await openPage(t);
  const data = report(3);
  data.rows[0].period.endDate = '2026-02-30';
  await page.respond(0, data);
  assert.match(page.byId('Status').textContent, /Unable to load/);
  assert.equal(page.byId('Retry').hidden, false);
  assert.equal(page.byId('DownloadCsv').disabled, true);
  assert.equal(page.byId('Body').children.length, 0);
});

test('validates elapsed calendar days separately from closed 14-day and 30-day windows', async t => {
  for (const [mode, startDate, endDate, windowDays, provisional, valid] of [
    ['14days', '2026-11-16', '2026-11-16', 1, true, true],
    ['14days', '2026-11-16', '2026-11-30', 15, true, false],
    ['14days', '2026-11-16', '2026-11-26', 14, true, false],
    ['14days', '2026-11-16', '2026-11-26', 11, false, false],
    ['30days', '2026-10-01', '2026-10-31', 31, true, true],
    ['30days', '2026-10-01', '2026-10-31', 31, false, false],
    ['30days', '2026-10-01', '2026-11-01', 32, true, false]
  ]) {
    await t.test(`${mode} ${startDate} to ${endDate} (${windowDays} days, provisional=${provisional})`, async child => {
      const page = await openPage(child, mode);
      const row = performanceRow(startDate, {orders: 1}, {period: {startDate, endDate, windowDays, provisional}});
      await page.respond(0, visitReport([row]));
      assert.equal(page.byId('Body').children.length, valid ? 1 : 0);
      assert.equal(page.byId('DownloadCsv').disabled, !valid);
    });
  }
});

test('column choices and keyboard widths persist while CSV retains hidden metrics and reset restores defaults', async t => {
  const page = await openPage(t);
  const data = report(5);
  data.groups[0].columns.push({key: 'orders', label: 'Ordered units', type: 'integer'});
  data.rows[0].values.orders = 8;
  await page.respond(0, data);
  const handles = () => page.byId('Head').descendants().filter(el => el.getAttribute('role') === 'separator');
  const orders = () => handles().find(el => el.getAttribute('aria-label') === 'Resize Product metrics · Ordered units');
  assert.equal(orders().getAttribute('aria-valuenow'), '112');
  orders().dispatch('keydown', {key: 'ArrowRight', preventDefault() {}});
  assert.equal(orders().getAttribute('aria-valuenow'), '120');
  const choose = page.byId('ColumnGroups').querySelectorAll('input').find(input => input.value === 'orders');
  choose.checked = false;
  choose.dispatch('change');
  assert.equal(orders(), undefined);
  assert.equal(page.byId('Body').children[0].cells[1].hidden, true);
  assert.ok(page.byId('Head').children[0].children.every(cell => cell.dataset.group !== 'overview'));
  page.byId('DownloadCsv').click();
  assert.match(withoutMetadata(await page.csv()), /Period,Ordered units,Auto - Clicks,Total - Clicks/);
  assert.match(withoutMetadata(await page.csv()), /Sept 2026,8,5,5/);
  assert.deepEqual(JSON.parse(window.localStorage.getItem('product-performance.columns.v1')),
    {hidden: ['orders'], widths: {orders: 120}});
  choose.checked = true;
  choose.dispatch('change');
  assert.equal(orders().getAttribute('aria-valuenow'), '120');
  page.byId('ResetColumns').click();
  assert.equal(orders().getAttribute('aria-valuenow'), '112');
  assert.ok(page.byId('ColumnGroups').querySelectorAll('input').every(input => input.checked));
});

test('CSV exports only the latest 20 displayed rows until Show everything is selected', async t => {
  const page = await openPage(t);
  const data = report(0);
  data.rows = Array.from({length: 25}, (_, index) => {
    const date = new Date(Date.UTC(2026, 0, 5 + index * 7)).toISOString().slice(0, 10);
    return performanceRow(date, {auto_clicks: index, total_clicks: index});
  });
  await page.respond(0, data);
  page.byId('DownloadCsv').click();
  const visible = (withoutMetadata(await page.csv())).split('\r\n');
  assert.equal(visible.length, 21);
  assert.equal(visible[1], '09 Feb 2026 - 22 Feb 2026,5,5');
  assert.equal(visible.at(-1), '22 Jun 2026 - 05 Jul 2026,24,24');
  assert.deepEqual(parseCsv(await page.csv())[1].slice(3, 7), ['2026-02-09', '2026-02-22', '14', 'false']);
  page.showEverything().checked = true;
  page.showEverything().dispatch('change');
  page.byId('DownloadCsv').click();
  const all = (withoutMetadata(await page.csv())).split('\r\n');
  assert.equal(all.length, 26);
  assert.equal(all[1], '05 Jan 2026 - 18 Jan 2026,0,0');
  assert.deepEqual(parseCsv(await page.csv())[1].slice(3, 7), ['2026-01-05', '2026-01-18', '14', 'false']);
  assert.deepEqual(all.slice(6), visible.slice(1));
});

test('CSV filenames and period headers follow the selected product and mode', async t => {
  const page = await openPage(t, undefined, 'SKU/Ș blue');
  const exportDate = new Date().toISOString().slice(0, 10);
  await page.respond(0, report(7));
  page.byId('DownloadCsv').click();
  assert.equal(page.downloads[0].fileName,
    `product-performance-${vendorId}-SKU_Ș-blue-14days-${exportDate}.csv`);
  page.periodSelect().value = '30days';
  page.periodSelect().dispatch('change');
  await page.respond(1, report(300, '2026-09-01', [], 30));
  page.byId('ProductSelect').value = 'OTHER';
  page.byId('ProductSelect').dispatch('change');
  await page.respond(2, report(42, '2026-10-02', [], 30));
  page.byId('DownloadCsv').click();
  assert.equal(page.downloads[1].fileName,
    `product-performance-${vendorId}-OTHER-30days-${exportDate}.csv`);
  assert.equal(withoutMetadata(await page.csv()), '\uFEFFPeriod,Auto - Clicks,Total - Clicks\r\n02 Oct 2026 - 31 Oct 2026,42,42');
});

test('CSV download stays disabled during loading, failure, empty results, and stale success', async t => {
  const page = await openPage(t);
  const assertDisabled = () => {
    assert.equal(page.byId('DownloadCsv').disabled, true);
    page.byId('DownloadCsv').dispatch('click');
    assert.equal(page.downloads.length, 0);
  };
  assertDisabled();
  await page.respond(0, report(7));
  assert.equal(page.byId('DownloadCsv').disabled, false);
  page.byId('ProductSelect').value = 'OTHER';
  page.byId('ProductSelect').dispatch('change');
  assertDisabled();
  page.requests[1].fail();
  await setImmediate();
  assertDisabled();
  page.byId('Retry').click();
  const empty = report(0);
  empty.rows = [];
  await page.respond(2, empty);
  assertDisabled();
  page.byId('Retry').click();
  page.byId('ProductSelect').value = productCode;
  page.byId('ProductSelect').dispatch('change');
  await page.respond(3, report(999));
  assertDisabled();
  await page.respond(4, report(4));
  assert.equal(page.byId('DownloadCsv').disabled, false);
  page.byId('DownloadCsv').click();
  assert.match(withoutMetadata(await page.csv()), /\r\n07 Sept 2026 - 20 Sept 2026,4,4$/);
});

test('period selection requests server aggregates and preserves vendor/product selection', async t => {
  const page = await openPage(t);
  assert.equal(page.requests[0].url.searchParams.get('period'), '14days');
  await page.respond(0, report(7));
  assert.equal(page.byId('Body').children[0].children[0].textContent, '07 Sept 2026 - 20 Sept 2026');
  const select = page.periodSelect();
  select.value = '30days';
  select.dispatch('change');
  assert.equal(page.byId('Body').textContent, '');
  assert.equal(page.requests.length, 2);
  for (const params of [page.requests[1].url.searchParams, window.location.searchParams]) {
    assert.equal(params.get('period'), '30days');
    assert.equal(params.get('vendorId'), vendorId);
    assert.equal(params.get('productCode'), productCode);
  }
  await page.respond(1, report(300, '2026-09-01', [], 30));
  assert.equal(page.byId('Body').children[0].children[0].textContent, '01 Sept 2026 - 30 Sept 2026');
  assert.equal(page.byId('Body').children[0].children[1].textContent, '300');
  assert.equal(page.periodSelect().value, '30days');
  assert.match(page.byId('Table').getAttribute('aria-label'), /^30-day/);
  assert.match(page.byId('Wrap').getAttribute('aria-label'), /^30-day/);
  assert.match(page.byId('Status').textContent, /^1 period/);
  assert.doesNotMatch(page.template, /mock|productPerformancePreview/);
});

test('canonical and legacy links normalize periods and invalid periods default to 14 days', async t => {
  for (const [requested, expected] of [['30days', '30days'], ['14days', '14days'], ['month', '30days'], ['week', '14days'], ['invalid', '14days']]) {
    await t.test(requested, async child => {
      const page = await openPage(child, requested);
      assert.equal(page.requests[0].url.searchParams.get('period'), expected);
      assert.equal(window.location.searchParams.get('period'), expected);
      await page.respond(0, expected === '30days' ? report(1, '2026-09-01', [], 30) : report(1));
      assert.equal(page.periodSelect().value, expected);
    });
  }
});

test('partial reports show expandable classification details safely and retain independent metrics', async t => {
  const page = await openPage(t);
  await page.respond(0, report(25, '2026-09-07', [classificationError,
    {...classificationError, adsetId: 35, matchTypes: [], message: '<img src=x onerror=alert(1)>'}]));
  assert.equal(page.byId('Errors').tag, 'details');
  assert.equal(page.byId('Errors').hidden, false);
  assert.equal(page.byId('Errors').open, false);
  assert.match(page.byId('ErrorSummary').textContent, /^Partial report: 2 data issues/);
  assert.match(page.byId('ErrorList').textContent, /Campaign 12 · Adset 34 · Report date 2026-09-07 · Match types: broad, exact/);
  assert.match(page.byId('ErrorList').textContent, /Adset 35.*Match types: none/);
  assert.match(page.byId('ErrorList').textContent, /<img src=x onerror=alert\(1\)>/);
  assert.deepEqual(page.byId('ErrorList').children.map(item => item.children), [[], []]);
  assert.equal(page.byId('Table').getAttribute('aria-describedby'), 'productPerformanceErrorSummary');
  const cells = page.byId('Body').children[0].children;
  assert.equal(cells[1].textContent, '25');
  assert.equal(cells[2].textContent, '—');
});

test('a stale period response cannot overwrite newer rows or restore old classification errors', async t => {
  const page = await openPage(t);
  await page.respond(0, report(7));
  const select = page.periodSelect();
  select.value = '30days';
  select.dispatch('change');
  select.value = '14days';
  select.dispatch('change');
  await page.respond(2, report(70));
  await page.respond(1, report(300, '2026-09-01', [classificationError]));
  assert.equal(page.byId('Body').children[0].children[1].textContent, '70');
  assert.equal(page.byId('Errors').hidden, true);
  assert.equal(page.byId('ErrorList').textContent, '');
  assert.match(page.byId('Status').textContent, /^1 period/);
  assert.equal(page.periodSelect().value, '14days');
  assert.equal(page.byId('DownloadCsv').disabled, false);
});

test('a stale period failure cannot clear newer data', async t => {
  const page = await openPage(t);
  await page.respond(0, report(7));
  const select = page.periodSelect();
  select.value = '30days';
  select.dispatch('change');
  select.value = '14days';
  select.dispatch('change');
  await page.respond(2, report(70));
  page.requests[1].fail();
  await setImmediate();
  assert.equal(page.byId('Body').children[0].children[1].textContent, '70');
  assert.equal(page.byId('Wrap').hidden, false);
  assert.equal(page.loggedErrors.length, 0);
  assert.equal(page.byId('DownloadCsv').disabled, false);
});

test('classification errors clear when changing selection and remain clear after failure and retry', async t => {
  const page = await openPage(t);
  await page.respond(0, report(7, '2026-09-07', [classificationError]));
  page.byId('ProductSelect').value = 'OTHER';
  page.byId('ProductSelect').dispatch('change');
  assert.equal(page.byId('Errors').hidden, true);
  assert.equal(page.byId('ErrorList').textContent, '');
  assert.equal(page.byId('Table').getAttribute('aria-describedby'), null);
  page.requests[1].fail();
  await setImmediate();
  assert.equal(page.byId('Errors').hidden, true);
  assert.equal(page.byId('Body').textContent, '');
  assert.match(page.byId('Status').textContent, /Unable to load product performance/);
  assert.equal(page.byId('Retry').hidden, false);
  page.byId('Retry').dispatch('click');
  assert.equal(page.requests[2].url.searchParams.get('productCode'), 'OTHER');
  assert.equal(page.requests[2].url.searchParams.get('period'), '14days');
  await page.respond(2, report(3));
  assert.equal(page.byId('Errors').hidden, true);
  assert.equal(page.byId('ErrorList').textContent, '');
  assert.equal(page.byId('Body').children[0].children[1].textContent, '3');
});
