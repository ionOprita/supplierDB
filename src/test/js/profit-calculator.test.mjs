import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {setImmediate} from 'node:timers/promises';
import test from 'node:test';

const origin = 'https://example.test';
const options = {
  vendorGroups: [
    {vendorGroup: 'J', categories: ['Baby products', 'Toys']},
    {vendorGroup: 'S', categories: ['Hair trimmers', 'Personal care']},
    {vendorGroup: 'Z', categories: []}
  ],
  defaultVendorGroup: 'S'
};
const dataUrl = source => `data:text/javascript;base64,${Buffer.from(source).toString('base64')}`;
const commonUrl = dataUrl(await readFile(new URL('../../main/resources/static/js/common.js', import.meta.url), 'utf8'));
const stockGroupsUrl = dataUrl(await readFile(new URL('../../main/resources/static/js/stock-groups.js', import.meta.url), 'utf8'));
const importsSource = await readFile(new URL('../../main/resources/static/js/importuri.js', import.meta.url), 'utf8');
const importsUrl = dataUrl(importsSource.replace("'./stock-groups.js'", JSON.stringify(stockGroupsUrl)));
let moduleId = 0;

class Element {
  constructor(tag = '') {
    this.tag = tag;
    this.children = [];
    this.dataset = {};
    this.listeners = new Map();
    this.attributes = new Map();
    this.value = '';
    this.text = '';
    this.disabled = false;
    this.hidden = false;
  }
  set innerHTML(value) { assert.equal(value, ''); this.replaceChildren(); }
  set textContent(value) { this.children = []; this.text = String(value); }
  get textContent() { return this.text + this.children.map(child => child.textContent).join(''); }
  appendChild(child) { this.children.push(child); return child; }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this.children = children; this.text = ''; this.value = ''; }
  setAttribute(name, value) { this.attributes.set(name, String(value)); }
  addEventListener(name, callback) {
    this.listeners.set(name, [...(this.listeners.get(name) || []), callback]);
  }
  dispatch(name) { for (const callback of this.listeners.get(name) || []) callback({target: this}); }
}

const product = (code, name = code, retracted = false) => ({productCode: code, name, pnk: `PNK-${code}`, retracted});
const products = [product('first', 'S. 2 - Trimmer'), product('second', 'S. 10 - Trimmer', true)];
const metricCell = (page, sourceRow, productIndex = 0) => page.body.children
  .find(row => Number(row.dataset.sourceRow) === sourceRow).children[productIndex + 1];
const returnRateCells = (page, productIndex = 0) => [53, 54]
  .map(row => metricCell(page, row, productIndex).textContent);
const preparationCostCells = (page, productIndex = 0) => [56, 83, 84, 87]
  .map(row => metricCell(page, row, productIndex).textContent);
const groupCostCells = (page, productIndex = 0) => [89, 91, 97, 98]
  .map(row => metricCell(page, row, productIndex).textContent);
const fbeFeeCells = (page, productIndex = 0) => [57, 58, 59, 60]
  .map(row => metricCell(page, row, productIndex).textContent);
const assertCategorySummary = (page, category = '', exposure = '') => assert.deepEqual(
  page.summary.children.map(row => row.children[1].textContent), [category, '', exposure, '', '']);

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return {promise, resolve, reject};
}

async function openPage(t, {categoryPage = true, search = '', response = options, failFirst = false,
  categoryRequest = async () => ({products})} = {}) {
  const template = categoryPage ? 'profit-by-category' : 'profit-exposure';
  const html = await readFile(new URL(`../../main/jte/${template}.jte`, import.meta.url), 'utf8');
  const elements = new Map([...html.matchAll(/id="([^"]+)"/g)].map(([, id]) => [id, new Element()]));
  const oldDocument = globalThis.document;
  const oldWindow = globalThis.window;
  t.after(() => {
    if (oldDocument === undefined) delete globalThis.document;
    else globalThis.document = oldDocument;
    if (oldWindow === undefined) delete globalThis.window;
    else globalThis.window = oldWindow;
  });
  const calls = [];
  globalThis.document = {
    getElementById: id => elements.get(id) || null,
    createElement: tag => new Element(tag)
  };
  globalThis.window = {
    location: new URL(`/private/${template}?${search}`, origin),
    history: {replaceState(state, title, url) { window.location = new URL(url, window.location); }}
  };
  t.mock.method(console, 'error', () => {});
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const requested = new URL(url, origin);
    calls.push(requested);
    assert.equal(init?.method ?? 'GET', 'GET');
    if (requested.pathname === '/app/profitCalculatorCategory') {
      return {ok: true, json: async () => categoryRequest(requested)};
    }
    assert.equal(requested.pathname, '/app/profitCalculatorOptions');
    return failFirst && calls.length === 1
      ? {ok: false, status: 503}
      : {ok: true, json: async () => response};
  });
  const layoutUrl = dataUrl(await readFile(new URL('../../main/resources/static/js/profit-calculator-layout.js', import.meta.url), 'utf8'));
  const tableSource = await readFile(new URL('../../main/resources/static/js/profit-calculator-table.js', import.meta.url), 'utf8');
  const tableUrl = dataUrl(tableSource.replace("'./profit-calculator-layout.js'", JSON.stringify(layoutUrl))
    .replace("'./importuri.js'", JSON.stringify(importsUrl)));
  const source = await readFile(new URL('../../main/resources/static/js/profit-calculator.js', import.meta.url), 'utf8');
  await import(dataUrl(source.replace("'./common.js'", JSON.stringify(commonUrl))
    .replace("'./profit-calculator-table.js'", JSON.stringify(tableUrl)) + `\n// fixture ${moduleId++}`));
  await setImmediate();
  return {
    calls,
    elements,
    group: elements.get('profitVendorGroupSelect'),
    category: elements.get('profitCategorySelect'),
    status: elements.get('profitCalculatorStatus'),
    retry: elements.get('profitCalculatorRetry'),
    head: elements.get('profitCategoryHead'),
    body: elements.get('profitCategoryBody'),
    summary: elements.get('profitCategorySummaryBody'),
    wrap: elements.get('profitCategoryWrap'),
    categoryNames: () => elements.get('profitCategorySelect').children.map(option => option.textContent)
  };
}

test('exposure page shows the database group letters and selects the server default', async t => {
  const page = await openPage(t, {categoryPage: false});
  assert.deepEqual(page.group.children.map(option => option.textContent), ['J', 'S', 'Z']);
  assert.equal(page.group.value, 'S');
  assert.equal(page.group.disabled, false);
  assert.equal(page.category, undefined);
  assert.equal(page.elements.has('profitCalculatorViewToggle'), false);
  assert.equal(window.location.searchParams.get('vendorGroup'), 'S');
  assert.deepEqual(page.calls.map(call => call.pathname), ['/app/profitCalculatorOptions']);
});

test('changing vendor group replaces category options and resets the selected category', async t => {
  const page = await openPage(t);
  assert.equal(page.category.value, 'Hair trimmers');
  assertCategorySummary(page, 'Hair trimmers');
  assert.deepEqual(page.categoryNames(), ['Hair trimmers', 'Personal care']);
  page.category.value = 'Personal care';
  page.category.dispatch('change');
  assertCategorySummary(page, 'Personal care');
  page.group.value = 'J';
  page.group.dispatch('change');
  assertCategorySummary(page, 'Baby products');
  await setImmediate();
  assert.deepEqual(page.categoryNames(), ['Baby products', 'Toys']);
  assert.equal(page.category.value, 'Baby products');
  assert.equal(window.location.searchParams.get('vendorGroup'), 'J');
  assert.equal(window.location.searchParams.get('category'), 'Baby products');
  assert.equal(page.calls.filter(call => call.pathname === '/app/profitCalculatorOptions').length, 1,
    'Changing filters uses the already loaded selector options');
  assert.equal(page.calls.at(-1).searchParams.get('vendorGroup'), 'J');
  assert.equal(page.calls.at(-1).searchParams.get('category'), 'Baby products');
  assertCategorySummary(page, 'Baby products');
  page.group.value = 'Z';
  page.group.dispatch('change');
  assertCategorySummary(page);
});

test('saved URLs restore a category belonging to the requested vendor group', async t => {
  const page = await openPage(t, {search: 'vendorGroup=J&category=Toys'});
  assert.equal(page.group.value, 'J');
  assert.equal(page.category.value, 'Toys');
  assert.deepEqual(page.categoryNames(), ['Baby products', 'Toys']);
  assertCategorySummary(page, 'Toys');
});

test('a category from another vendor group cannot remain selected', async t => {
  const page = await openPage(t, {search: 'vendorGroup=J&category=Personal%20care'});
  assert.equal(page.category.value, 'Baby products');
  assert.equal(window.location.searchParams.get('category'), 'Baby products');
});

test('a group without categories clears and disables the category selector', async t => {
  const page = await openPage(t, {search: 'vendorGroup=Z&category=Toys'});
  assert.equal(page.group.value, 'Z');
  assert.equal(page.group.disabled, false);
  assert.equal(page.category.value, '');
  assert.equal(page.category.disabled, true);
  assert.equal(window.location.searchParams.has('category'), false);
  assert.match(page.status.textContent, /no categor/i);
  assertCategorySummary(page);
});

test('no available vendor groups leaves both selectors disabled', async t => {
  const page = await openPage(t, {response: {vendorGroups: [], defaultVendorGroup: null}});
  assert.equal(page.group.disabled, true);
  assert.equal(page.category.disabled, true);
  assert.match(page.status.textContent, /no vendor groups/i);
  assertCategorySummary(page);
});

test('failed options loading can be retried', async t => {
  const page = await openPage(t, {failFirst: true});
  assert.equal(page.group.disabled, true);
  assert.equal(page.category.disabled, true);
  assert.equal(page.retry.hidden, false);
  assertCategorySummary(page);
  page.retry.dispatch('click');
  await setImmediate();
  assert.equal(page.calls.filter(call => call.pathname === '/app/profitCalculatorOptions').length, 2);
  assert.equal(page.group.value, 'S');
  assert.equal(page.category.value, 'Hair trimmers');
  assert.equal(page.retry.hidden, true);
  assertCategorySummary(page, 'Hair trimmers');
});

test('the matrix fills only product identity and display-only retracted checkboxes', async t => {
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    product('first', '<em>Actual name</em>'),
    {...product('second', null, true), pnk: null}
  ]})});
  assert.equal(page.head.children.length, 3);
  const [names, pnks, retracted] = page.head.children;
  assert.equal(names.children[1].textContent, '<em>Actual name</em>');
  assert.equal(names.children[1].children.length, 0, 'Names are literal text');
  assert.equal(names.children[2].textContent, '');
  assert.equal(pnks.children[1].textContent, 'PNK-first');
  assert.equal(pnks.children[2].textContent, '');
  assert.deepEqual(retracted.children.slice(1).map(cell => cell.children[0].checked), [false, true]);
  assert.ok(retracted.children.slice(1).every(cell => cell.children[0].disabled));
  assert.ok(page.body.children.every(row => row.children.length === 3));
  assert.ok(page.body.children.every(row => row.children.slice(1).every(cell => !cell.textContent && !cell.children.length)));
  assertCategorySummary(page, 'Hair trimmers');
  assert.match(page.body.textContent, /Total Venit\/Unitate \(RON\)/);
  assert.match(page.body.textContent, /Profit net \(dupa costul banilor si inflatie\)/);
  assert.equal(page.body.children[0].dataset.sourceRow, 10);
  assert.equal(page.body.children.at(-1).dataset.sourceRow, 107);
});

test('empty product results preserve labels and remove all product columns', async t => {
  const page = await openPage(t, {categoryRequest: async () => ({products: []})});
  assert.ok(page.head.children.every(row => row.children.length === 1));
  assert.ok(page.body.children.every(row => row.children.length === 1));
  assert.match(page.body.textContent, /Total Venit\/Unitate/);
  assert.match(page.status.textContent, /no products/i);
  assertCategorySummary(page, 'Hair trimmers');
  assert.equal(page.wrap.attributes.get('aria-busy'), 'false');
});

test('the detailed matrix displays reference prices but omits Google Ads, company and tax status rows', async t => {
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('first'), emagSalePriceRon: 1234.5, incomeProfitTax: 'Profit', vatPayer: true,
      companyName: 'Sellfusion SRL', calculated: {googleAdsCostRon: 0}},
    {...product('second'), emagSalePriceRon: 0, incomeProfitTax: 'Venit', vatPayer: false}
  ]})});
  assert.equal(metricCell(page, 48).textContent, '1,234.50');
  assert.equal(metricCell(page, 48, 1).textContent, '0.00');
  assert.ok(page.body.children.every(row => ![63, 70, 71, 72].includes(Number(row.dataset.sourceRow))));
  assertCategorySummary(page, 'Hair trimmers');
});

test('the view toggle preserves the read-only rows across category changes', async t => {
  const page = await openPage(t);
  const toggle = page.elements.get('profitCalculatorViewToggle');
  const hiddenRows = () => page.body.children.filter(row => row.hidden).map(row => Number(row.dataset.sourceRow));
  const simplifiedRows = [48, 49, 50, 51, 52, 56, 57, 58, 59, 60, 61, 64, 65, 66, 67, 68, 69,
    81, 82, 89, 94, 95, 96, 97, 98, 102, 103];
  const renderedRows = () => page.body.children.map(row => Number(row.dataset.sourceRow));
  const detailedRows = renderedRows();

  assert.ok(detailedRows.every(row => row < 40 || row > 45));
  assert.doesNotMatch(page.body.textContent, /Date pe care putem sa le introducem manual/);
  assert.deepEqual(hiddenRows(), []);
  toggle.dispatch('click');
  assert.equal(toggle.attributes.get('aria-pressed'), 'true');
  assert.deepEqual(hiddenRows(), simplifiedRows);
  assert.deepEqual(renderedRows(), detailedRows);
  assert.equal(page.calls.length, 2, 'Switching views does not fetch data');

  page.category.value = 'Personal care';
  page.category.dispatch('change');
  assert.deepEqual(hiddenRows(), simplifiedRows);
  await setImmediate();
  assert.deepEqual(hiddenRows(), simplifiedRows);
  assertCategorySummary(page, 'Personal care');

  toggle.dispatch('click');
  assert.equal(toggle.attributes.get('aria-pressed'), 'false');
  assert.deepEqual(hiddenRows(), []);
  assert.deepEqual(renderedRows(), detailedRows);
  assert.equal(page.calls.length, 3, 'Only changing categories fetches data');
});

test('missing source values and ineligible products keep reference prices empty', async t => {
  const populated = {emagSalePriceRon: 169.99};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('nulls'), emagSalePriceRon: null},
    product('missing-fields'),
    {...product('retracted', 'Retracted product', true), ...populated},
    {...product('missing-pnk'), ...populated, pnk: null},
    {...product('blank-pnk'), ...populated, pnk: ' \t\n'}
  ]})});
  for (let index = 0; index < 5; index++) {
    const value = metricCell(page, 48, index);
    assert.equal(value.textContent, '');
    assert.equal(value.children.length, 0);
  }
});

test('the category shows estimated import lots and exposure with the appropriate units', async t => {
  const calculated = {
    stock: {
      previous: {id: 'older', reference: '<em>48A</em>', method: 'RAIL', quantity: 200},
      current: {id: 'current', reference: '49A', method: 'SEA', quantity: 300},
      next: {id: 'incoming', reference: '50B', method: 'AIR', quantity: 25.5},
      transitDays: 75, daysSinceDelivery: 0, daysUntilDepletion: 9.25,
      averageDaysInStock: 43.75, remainingUnits: 215, nextDaysSinceDelivery: null
    },
    purchaseCostRon: 25.25, transportCostRon: 5, importVatCostRon: 6.5, customsDutyCostRon: 0,
    exposurePerUnitRon: 36.75, previousMonthExposureRon: 3675
  };
  const page = await openPage(t, {categoryRequest: async () => ({
    previousMonthExposureRon: 3675,
    products: [
      {...product('one'), calculated},
      {...product('old', 'Retracted', true), calculated},
      {...product('unknown'), calculated: {stock: null, exposurePerUnitRon: null}}
    ]
  })});
  assertCategorySummary(page, 'Hair trimmers', '3,675.00');
  assert.match(page.summary.textContent, /cost unitar curent/);
  assert.deepEqual(Array.from({length: 14}, (_, index) => metricCell(page, 10 + index).textContent),
    ['<em>48A</em>', 'RAIL', '49A', 'SEA', '75', '0', '9.25', '43.75', '300', '215', '50B', 'AIR', '', '25.5']);
  assert.equal(metricCell(page, 10).children[0].href, '/private/importuri?group=S&import=older&pnk=PNK-one');
  const costs = [28, 36, 49, 50, 51, 52, 77, 78, 79, 80];
  assert.deepEqual(costs.map(row => metricCell(page, row).textContent),
    ['36.75', '3,675.00', '25.25', '5.00', '6.50', '0.00', '25.25', '5.00', '6.50', '0.00']);
  for (const row of [10, 14, 28, ...costs]) {
    assert.equal(metricCell(page, row, 1).textContent, '');
    assert.equal(metricCell(page, row, 2).textContent, '');
  }
});

test('category changes replace reference values, monthly units, return rates and FBE fees', async t => {
  const page = await openPage(t, {categoryRequest: url => ({products: [
    url.searchParams.get('category') === 'Hair trimmers'
      ? {...product('old'), emagSalePriceRon: 169.99,
        calculated: {previousMonthGrossUnits: 1234, returnRate: 0.1, refusalRate: 0.025,
          fbeProcessingCostRon: 3.5, fbeReturnCostRon: 1.8,
          fbeWithdrawalCostRon: 2, fbeDisposalCostRon: 2}}
      : {...product('new'), emagSalePriceRon: 89,
        calculated: {previousMonthGrossUnits: 7, returnRate: null, refusalRate: 0,
          fbeProcessingCostRon: 5.5, fbeReturnCostRon: null,
          fbeWithdrawalCostRon: 3.2, fbeDisposalCostRon: 2.1}}
  ]})});
  assert.equal(metricCell(page, 48).textContent, '169.99');
  assert.equal(metricCell(page, 35).textContent, '1,234');
  assert.deepEqual(returnRateCells(page), ['10%', '2.5%']);
  assert.deepEqual(fbeFeeCells(page), ['3.50', '1.80', '2.00', '2.00']);
  page.category.value = 'Personal care';
  page.category.dispatch('change');
  assert.ok(page.body.children.every(row => row.children.length === 1));
  await setImmediate();
  assert.equal(metricCell(page, 48).textContent, '89.00');
  assert.equal(metricCell(page, 35).textContent, '7');
  assert.deepEqual(returnRateCells(page), ['', '0%']);
  assert.deepEqual(fbeFeeCells(page), ['5.50', '', '3.20', '2.10']);
});

test('return and refusal rates display percentages with zero, missing values and product eligibility', async t => {
  const calculated = {returnRate: 0.12345678, refusalRate: 0.005};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated},
    {...product('zero'), calculated: {returnRate: 0, refusalRate: 0}},
    {...product('only-return'), calculated: {returnRate: 0.04, refusalRate: null}},
    {...product('only-refusal'), calculated: {returnRate: null, refusalRate: 0.07}},
    product('missing'),
    {...product('retracted', 'Retracted', true), calculated},
    {...product('no-pnk'), pnk: null, calculated},
    {...product('blank-pnk'), pnk: ' \t', calculated}
  ]})});
  assert.deepEqual(returnRateCells(page), ['12.3457%', '0.5%']);
  assert.deepEqual(returnRateCells(page, 1), ['0%', '0%']);
  assert.deepEqual(returnRateCells(page, 2), ['4%', '']);
  assert.deepEqual(returnRateCells(page, 3), ['', '7%']);
  for (let index = 4; index < 8; index++) assert.deepEqual(returnRateCells(page, index), ['', '']);
  for (const row of [55, 83, 84, 85]) assert.equal(metricCell(page, row).textContent, '');
});

test('FBE reference fees display RON amounts and preserve zero, partial unknowns and eligibility', async t => {
  const known = {fbeProcessingCostRon: 3.5, fbeReturnCostRon: 1.8,
    fbeWithdrawalCostRon: 2, fbeDisposalCostRon: 2};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated: known},
    {...product('zero'), calculated: Object.fromEntries(Object.keys(known).map(key => [key, 0]))},
    {...product('partial'), calculated: {fbeProcessingCostRon: null, fbeReturnCostRon: 0.3,
      fbeWithdrawalCostRon: null, fbeDisposalCostRon: 1.1}},
    product('missing'),
    {...product('retracted', 'Retracted', true), calculated: known},
    {...product('no-pnk'), pnk: null, calculated: known},
    {...product('blank-pnk'), pnk: ' \t', calculated: known}
  ]})});
  assert.deepEqual(fbeFeeCells(page), ['3.50', '1.80', '2.00', '2.00']);
  assert.deepEqual(fbeFeeCells(page, 1), ['0.00', '0.00', '0.00', '0.00']);
  assert.deepEqual(fbeFeeCells(page, 2), ['', '0.30', '', '1.10']);
  for (let index = 3; index < 7; index++) assert.deepEqual(fbeFeeCells(page, index), ['', '', '', '']);
  for (const row of [61, 83, 84, 85, 87]) assert.equal(metricCell(page, row).textContent, '');
});

test('Date Calcul costs use the existing amount format', async t => {
  const calculated = {warehousePreparationCostRon: 2.005, refusalCostRon: 0.1234,
    defectiveProductCostRon: 0, parcelPreparationCostRon: null, geniusCostRon: 3.388,
    accountingCostPerUnitRon: 1.125, employeeCostPerUnitRon: 1250.4, miscellaneousCostPerUnitRon: 0.095};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated},
    {...product('unknown'), calculated: {warehousePreparationCostRon: 0, refusalCostRon: null,
      defectiveProductCostRon: null, parcelPreparationCostRon: null, geniusCostRon: 0,
      accountingCostPerUnitRon: null, employeeCostPerUnitRon: 0}},
    {...product('retracted', 'Retracted', true), calculated},
    {...product('no-pnk'), pnk: null, calculated}
  ]})});
  assert.deepEqual(preparationCostCells(page), ['2.01', '0.12', '0.00', '']);
  assert.deepEqual(preparationCostCells(page, 1), ['0.00', '', '', '']);
  assert.deepEqual(preparationCostCells(page, 2), ['', '', '', '']);
  assert.deepEqual(preparationCostCells(page, 3), ['', '', '', '']);
  assert.deepEqual(groupCostCells(page), ['3.39', '1.13', '1,250.40', '0.10']);
  assert.deepEqual(groupCostCells(page, 1), ['0.00', '', '0.00', '']);
  assert.deepEqual(groupCostCells(page, 2), ['', '', '', '']);
  assert.deepEqual(groupCostCells(page, 3), ['', '', '', '']);
});

test('monthly gross units display as integers while zero, unknown and ineligible products remain blank', async t => {
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated: {previousMonthGrossUnits: 1234}},
    {...product('zero'), calculated: {previousMonthGrossUnits: 0}},
    {...product('unknown'), calculated: {previousMonthGrossUnits: null}},
    product('missing'),
    {...product('retracted', 'Retracted', true), calculated: {previousMonthGrossUnits: 12}},
    {...product('no-pnk'), pnk: null, calculated: {previousMonthGrossUnits: 12}}
  ]})});
  assert.equal(metricCell(page, 35).textContent, '1,234');
  for (let index = 1; index < 6; index++) assert.equal(metricCell(page, 35, index).textContent, '');
  for (const row of [36, 37]) {
    for (let index = 0; index < 6; index++) assert.equal(metricCell(page, row, index).textContent, '');
  }
  assertCategorySummary(page, 'Hair trimmers');
});

test('per-product prices and commission results display independently', async t => {
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('first'), emagSalePriceRon: 100,
      calculated: {effectiveSalePriceRon: 100, effectiveCommissionRate: 0.14, commissionCostRon: 14}},
    {...product('second'), emagSalePriceRon: 200,
      calculated: {effectiveSalePriceRon: 200, effectiveCommissionRate: 0.18, commissionCostRon: 36}},
    {...product('zero'), emagSalePriceRon: 0,
      calculated: {effectiveSalePriceRon: 0, effectiveCommissionRate: 0, commissionCostRon: 0}},
    {...product('unknown'), calculated: {effectiveSalePriceRon: null, effectiveCommissionRate: null, commissionCostRon: null}}
  ]})});
  for (const row of [26, 48, 75]) {
    assert.deepEqual([0, 1, 2, 3].map(index => metricCell(page, row, index).textContent), ['100.00', '200.00', '0.00', '']);
  }
  assert.deepEqual([0, 1, 2, 3].map(index => metricCell(page, 76, index).textContent), ['14%', '18%', '0%', '']);
  assert.deepEqual([0, 1, 2, 3].map(index => metricCell(page, 86, index).textContent), ['14.00', '36.00', '0.00', '']);
  assertCategorySummary(page, 'Hair trimmers');
});

test('confirmed zero costs display as amounts while unknown and ineligible results stay blank', async t => {
  const costRows = [64, 100, 101, 105, 106];
  const calculated = {socialMediaAdsCostRon: 0,
    turnoverTaxCostRon: 0, vatCostRon: 0, profitTaxCostRon: 0, dividendTaxCostRon: 0};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated},
    {...product('nulls'), calculated: Object.fromEntries(Object.keys(calculated).map(key => [key, null]))},
    product('missing'),
    {...product('retracted', 'Retracted', true), calculated},
    {...product('no-pnk'), pnk: null, calculated}
  ]})});
  for (const row of costRows) {
    assert.equal(metricCell(page, row).textContent, '0.00');
    for (let index = 1; index < 5; index++) assert.equal(metricCell(page, row, index).textContent, '');
  }
  for (const row of [28, 29, 30, 103, 104, 107]) assert.equal(metricCell(page, row).textContent, '');
  assertCategorySummary(page, 'Hair trimmers');
});

test('category changes clear zero costs before loading unknown results for the next category', async t => {
  const calculated = {socialMediaAdsCostRon: 0,
    turnoverTaxCostRon: 0, vatCostRon: 0, profitTaxCostRon: 0, dividendTaxCostRon: 0};
  const page = await openPage(t, {categoryRequest: async url => ({products: [
    url.searchParams.get('category') === 'Hair trimmers'
      ? {...product('old'), calculated}
      : {...product('new'), calculated: Object.fromEntries(Object.keys(calculated).map(key => [key, null]))}
  ]})});
  assert.equal(metricCell(page, 100).textContent, '0.00');
  page.category.value = 'Personal care';
  page.category.dispatch('change');
  assert.ok(page.body.children.every(row => row.children.length === 1));
  await setImmediate();
  for (const row of [64, 88, 100, 101, 105, 106]) assert.equal(metricCell(page, row).textContent, '');
});

test('a delayed category response cannot overwrite the latest selected category', async t => {
  const initial = deferred();
  const latest = deferred();
  const page = await openPage(t, {categoryRequest: url => url.searchParams.get('category') === 'Hair trimmers'
    ? initial.promise : latest.promise});
  assertCategorySummary(page, 'Hair trimmers');
  page.category.value = 'Personal care';
  page.category.dispatch('change');
  assertCategorySummary(page, 'Personal care');
  assert.ok(page.head.children.every(row => row.children.length === 1), 'Old product columns clear immediately');
  assert.match(page.body.textContent, /Total Venit\/Unitate/);
  latest.resolve({products: [{...product('latest'), calculated: {previousMonthGrossUnits: 23,
    fbeProcessingCostRon: 4.2, fbeReturnCostRon: 2.1, fbeWithdrawalCostRon: 2, fbeDisposalCostRon: 3}}]});
  await setImmediate();
  initial.resolve({products: [{...product('old'), calculated: {previousMonthGrossUnits: 99,
    fbeProcessingCostRon: 30, fbeReturnCostRon: 15, fbeWithdrawalCostRon: 12, fbeDisposalCostRon: 12}}]});
  await setImmediate();
  assert.equal(page.head.children[0].children[1].textContent, 'latest');
  assert.equal(metricCell(page, 35).textContent, '23');
  assert.deepEqual(fbeFeeCells(page), ['4.20', '2.10', '2.00', '3.00']);
  assert.equal(page.status.hidden, true);
  assertCategorySummary(page, 'Personal care');
});

test('a stale product failure cannot replace the current successful table', async t => {
  const initial = deferred();
  const page = await openPage(t, {categoryRequest: url => url.searchParams.get('category') === 'Hair trimmers'
    ? initial.promise : {products: [product('current')]}});
  page.category.value = 'Personal care';
  page.category.dispatch('change');
  await setImmediate();
  initial.reject(new Error('Old request failed'));
  await setImmediate();
  assert.equal(page.head.children[0].children[1].textContent, 'current');
  assert.equal(page.retry.hidden, true);
  assert.equal(page.status.hidden, true);
});

test('product failure keeps labels and retries the current selection without reloading options', async t => {
  let attempts = 0;
  const page = await openPage(t, {search: 'vendorGroup=J&category=Toys', categoryRequest: async () => {
    if (++attempts === 1) throw new Error('Product load failed');
    return {products: [product('toy')]};
  }});
  assert.equal(page.retry.hidden, false);
  assert.ok(page.head.children.every(row => row.children.length === 1));
  assertCategorySummary(page, 'Toys');
  assert.match(page.body.textContent, /Total Venit\/Unitate/);
  page.retry.dispatch('click');
  await setImmediate();
  assert.equal(page.head.children[0].children[1].textContent, 'toy');
  assert.equal(page.group.value, 'J');
  assert.equal(page.category.value, 'Toys');
  assert.equal(page.calls.filter(call => call.pathname === '/app/profitCalculatorOptions').length, 1);
  assert.equal(page.retry.hidden, true);
  assertCategorySummary(page, 'Toys');
});

test('fulfillment-dependent costs stay blank except for a known zero replacement rate', async t => {
  const known = {replacementRate: 0.025, replacementCostRon: null,
    parcelPreparationCostRon: null, storageCostRon: null, inflationCostRon: 0};
  const page = await openPage(t, {categoryRequest: async () => ({products: [
    {...product('known'), calculated: known},
    {...product('zero'), calculated: {replacementRate: 0, replacementCostRon: 0, inflationCostRon: null}},
    product('unknown'),
    {...product('retracted', 'Retracted', true), calculated: known},
    {...product('no-pnk'), pnk: null, calculated: known}
  ]})});
  assert.deepEqual([0, 1, 2, 3, 4].map(index => metricCell(page, 55, index).textContent), ['2.5%', '0%', '', '', '']);
  assert.deepEqual([0, 1, 2, 3, 4].map(index => metricCell(page, 85, index).textContent), ['', '0.00', '', '', '']);
  for (const row of [87, 88]) assert.equal(metricCell(page, row).textContent, '');
  assert.deepEqual([0, 1, 2, 3, 4].map(index => metricCell(page, 102, index).textContent), ['0.00', '', '', '', '']);
});
