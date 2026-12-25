import assert from 'node:assert/strict';
import test from 'node:test';
import {setImmediate} from 'node:timers/promises';
import {calculateSimulation} from '../../main/resources/static/js/profit-simulation.js';
import {detailedOnlyRows} from '../../main/resources/static/js/profit-calculator-layout.js';

const averageDaysPerMonth = 365 / 12;
const usdToRonRate = 4;
const scenario = {
  salePrice: 120, commissionRate: 0.1, monthlyUnits: 100,
  purchaseUsd: 10, freightUsd: 2.5, dutyRate: 0.1, importVatRate: 0.2,
  transportMethod: 'SEA', transitDays: 30, depletionDays: 60, capitalRate: 0, inflationRate: 0,
  fulfillment: 'Minulescu', returnRate: 0.05, refusalRate: 0.02, replacementRate: 0.01,
  fbeProcessing: 5, warehousePreparation: 2.4, packing: 1, courier: 5, geniusShare: 0.25, geniusFee: 4,
  emagAdsRate: 0.05, googleAds: 1, socialAds: 2, reviews: 1, eee: 0.5, battery: 0, packaging: 0.5, sms: 0.5,
  groupMonthlyUnits: 1000, monthlyAccounting: 1200, monthlyEmployees: 2000, monthlyMiscellaneous: 1000,
  monthlyInterest: 500, vatPayer: 'Da', vatRate: 0.2, regime: 'Profit', profitTaxRate: 0.2, dividendTaxRate: 0.1
};

function close(actual, expected) {
  assert.ok(Number.isFinite(actual) && Math.abs(actual - expected) < 1e-9, `Expected ${expected}, got ${actual}`);
}

test('calculates a VAT-paying warehouse scenario through monthly profit', () => {
  const results = calculateSimulation(scenario, averageDaysPerMonth, usdToRonRate);
  const expected = {
    purchase: 40, freight: 10, duty: 5, importVat: 11, exposure: 66, averageStockDays: 30,
    refusal: 0.12, defective: 3.48, replacement: 0.132, commission: 12, preparation: 2.4, storage: 0,
    sms: 0.6, accounting: 1.2, emagAds: 6, ads: 10.8, interest: 0.5, turnoverTax: 0, netVat: 5.828,
    pretaxProfit: 10.34, profitTax: 2.068, dividendTax: 0.8272, totalCost: 112.5552, netProfit: 7.4448,
    cashRetained: 57.4448, margin: 7.4448 / 120, roi: 7.4448 / 66, monthlyExposure: 6600, monthlyProfit: 744.48
  };
  for (const [key, amount] of Object.entries(expected)) close(results[key], amount);
  close(results.totalCost + results.netProfit, scenario.salePrice);
});

test('applies FBE handling, AIR financing and turnover tax for a VAT nonpayer', () => {
  const assumptions = {...scenario, fulfillment: 'eMAG', warehousePreparation: null,
    fbeReturn: 2, fbeWithdrawal: 3, fbeStorage: 4, vatPayer: 'Nu', regime: 'Venit',
    turnoverVatRate: 0.2, incomeTaxRate: 0.03, profitTaxRate: null, dividendTaxRate: null,
    transportMethod: 'AIR', capitalRate: 0.1, inflationRate: 0.1};
  const results = calculateSimulation(assumptions, averageDaysPerMonth, usdToRonRate);
  const financingFactor = 1.1 ** (30 / averageDaysPerMonth) - 1;
  const inflationFactor = 1.1 ** (60 / averageDaysPerMonth) - 1;
  close(results.preparation, 6);
  close(results.storage, 4.8);
  close(results.defective, 0.05 * (84 + (50 + 66) * financingFactor));
  close(results.replacement, 0.168);
  close(results.turnoverTax, 3.15);
  assert.equal(results.profitTax, 0);
  assert.equal(results.dividendTax, 0);
  assert.equal(results.netVat, 0);
  close(results.pretaxProfit + results.totalCost - assumptions.salePrice,
    (50 + 66) * financingFactor + 66 * inflationFactor);
  const sea = calculateSimulation({...assumptions, transportMethod: 'SEA'}, averageDaysPerMonth, usdToRonRate);
  close(results.totalCost - sea.totalCost, (50 - 40) * financingFactor * 1.05);
});

test('compounds inflation on full exposure for every transport method', () => {
  const inflation = 66 * (1.1 ** (60 / averageDaysPerMonth) - 1);
  for (const transportMethod of ['AIR', 'SEA', 'RAIL', 'TRUCK']) {
    const assumptions = {...scenario, transportMethod};
    const baseline = calculateSimulation(assumptions, averageDaysPerMonth, usdToRonRate);
    const inflated = calculateSimulation({...assumptions, inflationRate: 0.1}, averageDaysPerMonth, usdToRonRate);
    close(inflated.totalCost - baseline.totalCost, inflation);
    close(baseline.netProfit - inflated.netProfit, inflation);
  }
});

test('leaves missing results blank and keeps zero and loss results known', () => {
  const partial = calculateSimulation({fulfillment: 'Minulescu', refusalRate: 0, returnRate: 0, replacementRate: 0,
    emagAdsRate: 0, vatPayer: 'Nu', regime: 'Venit'}, averageDaysPerMonth, null);
  for (const key of ['storage', 'refusal', 'defective', 'replacement', 'emagAds', 'netVat', 'profitTax', 'dividendTax']) {
    assert.equal(partial[key], 0);
  }
  for (const key of ['purchase', 'preparation', 'accounting', 'turnoverTax', 'netProfit', 'monthlyProfit', 'roi']) {
    assert.equal(partial[key], null);
  }
  const loss = calculateSimulation({...scenario, salePrice: 0, profitTaxRate: null, dividendTaxRate: null},
    averageDaysPerMonth, usdToRonRate);
  assert.ok(loss.netProfit < 0);
  assert.equal(loss.profitTax, 0);
  assert.equal(loss.dividendTax, 0);
  assert.equal(loss.margin, null);
  const noExposure = calculateSimulation({...scenario, purchaseUsd: 0, freightUsd: 0, monthlyUnits: 0},
    averageDaysPerMonth, null);
  assert.equal(noExposure.exposure, 0);
  assert.equal(noExposure.roi, null);
  assert.equal(noExposure.monthlyProfit, 0);
  const noGroupSales = calculateSimulation({...scenario, groupMonthlyUnits: 0}, averageDaysPerMonth, usdToRonRate);
  assert.equal(noGroupSales.accounting, null);
  assert.equal(noGroupSales.interest, null);
  assert.equal(noGroupSales.netProfit, null);
});

class Element {
  constructor() {
    this.children = [];
    this.dataset = {};
    this.attributes = {};
    this.listeners = {};
    this.validity = {};
    this.value = '';
  }

  get valueAsNumber() { return this.value === '' ? NaN : Number(this.value); }
  appendChild(child) { this.children.push(child); }
  append(...children) { this.children.push(...children); }
  setAttribute(key, value) { this.attributes[key] = value; }
  addEventListener(name, listener) { this.listeners[name] = listener; }
}

async function openSimulation(t, instance, fetch) {
  const form = new Element();
  form.dataset.averageDaysPerMonth = String(averageDaysPerMonth);
  const results = new Element();
  const status = new Element();
  const retry = new Element();
  const rateStatus = new Element();
  rateStatus.hidden = true;
  const roots = {profitSimulationInputs: form, profitSimulationResults: results,
    profitSimulationStatus: status, profitSimulationRetry: retry, profitSimulationRateStatus: rateStatus};
  t.mock.method(globalThis, 'fetch', fetch);
  globalThis.document = {createElement: () => new Element(), getElementById: id => roots[id]};
  globalThis.window = new Element();
  t.after(() => {
    delete globalThis.document;
    delete globalThis.window;
  });
  await import(`../../main/resources/static/js/profit-simulation.js?${instance}`);
  await setImmediate();

  const descendants = root => root.children.flatMap(child => [child, ...descendants(child)]);
  const inputs = descendants(form);
  const outputs = descendants(results).filter(node => node.dataset.sourceRow != null);
  const byRow = new Map(outputs.map(node => [node.dataset.sourceRow, node]));
  return {input: key => inputs.find(node => node.name === key), byRow, form, retry, status, rateStatus};
}

test('renders only simplified computed results and updates them from the form', async t => {
  const payloads = [];
  const {input, byRow, form} = await openSimulation(t, 'form', (url, options) => {
    assert.equal(url, '/app/profitCalculatorSimulation');
    if (options.method === 'POST') {
      payloads.push(JSON.parse(options.body));
      return new Response(null, {status: 204});
    }
    return Response.json({usdToRonRate});
  });
  assert.deepEqual([...byRow.keys()].sort((a, b) => a - b), [
    17, 27, 28, 29, 30, 31, 32, 36, 37, 62, 77, 78, 79, 80, 83, 84, 85, 86, 87, 88, 90, 91, 92, 99, 100, 101,
    104, 105, 106
  ]);
  assert.ok([...byRow.keys()].every(row => !detailedOnlyRows.has(row)));
  assert.ok([...byRow.values()].every(node => node.value === '—'));

  input('salePrice').value = '100';
  input('commissionRate').value = '14';
  form.listeners.input();
  assert.equal(byRow.get(86).value, '14.00');

  input('commissionRate').value = '101';
  form.listeners.input();
  assert.equal(byRow.get(86).value, '—');
  assert.equal(input('commissionRate').attributes['aria-invalid'], 'true');

  input('commissionRate').value = '0';
  form.listeners.input();
  assert.equal(byRow.get(86).value, '0.00');
  assert.equal(input('commissionRate').attributes['aria-invalid'], 'false');
  input('commissionRate').value = '';
  form.listeners.change();
  assert.equal(byRow.get(86).value, '—');
  await setImmediate();
  assert.deepEqual(payloads, [{salePrice: 100}]);
});

test('restores the saved scenario and retries an unsuccessful valid patch', async t => {
  const assumptions = {...scenario, salePrice: 100, commissionRate: 0.14, dutyRate: 0, capitalRate: 0.1, inflationRate: 0.1};
  const storedValues = {...assumptions, commissionRate: 14, importVatRate: 20, capitalRate: 10, inflationRate: 10,
    returnRate: 5, refusalRate: 2, replacementRate: 1, geniusShare: 25, emagAdsRate: 5, vatRate: 20,
    profitTaxRate: 20, dividendTaxRate: 10, daysPerMonth: 10, usdToRonRate, exchangeRate: 9};
  const payloads = [];
  const {input, byRow, form, retry, status, rateStatus} = await openSimulation(t, 'saved', (url, options) => {
    if (options.method !== 'POST') return Response.json(storedValues);
    payloads.push(JSON.parse(options.body));
    return new Response(null, {status: payloads.length === 1 ? 500 : 204});
  });
  assert.equal(input('commissionRate').value, '14');
  assert.equal(input('dutyRate').value, '0');
  assert.equal(input('daysPerMonth'), undefined);
  assert.equal(input('exchangeRate'), undefined);
  assert.equal(input('usdToRonRate'), undefined);
  assert.equal(rateStatus.hidden, true);
  assert.equal(byRow.get(77).value, '40.00');
  assert.equal(byRow.get(78).value, '10.00');
  assert.equal(byRow.get(86).value, '14.00');
  const expectedProfit = calculateSimulation(assumptions, averageDaysPerMonth, usdToRonRate).netProfit;
  assert.equal(byRow.get(30).value, expectedProfit.toFixed(2));
  input('purchaseUsd').value = '12.5';
  input('salePrice').value = '101';
  input('dutyRate').value = '';
  input('commissionRate').value = '101';
  form.listeners.change();
  await setImmediate();
  assert.equal(retry.hidden, false);
  assert.equal(byRow.get(77).value, '50.00');
  assert.equal(byRow.get(86).value, '—');
  await retry.listeners.click();
  assert.equal(retry.hidden, true);
  assert.match(status.textContent, /este salvată/);
  const changes = {salePrice: 101, purchaseUsd: 12.5, dutyRate: null};
  assert.deepEqual(payloads, [changes, changes]);
});

test('shows a missing BNR rate and still saves scenario inputs', async t => {
  const payloads = [];
  const {input, byRow, form, rateStatus} = await openSimulation(t, 'missing-rate', (url, options) => {
    if (options.method !== 'POST') return Response.json({purchaseUsd: 10, freightUsd: 0, usdToRonRate: null});
    payloads.push(JSON.parse(options.body));
    return new Response(null, {status: 204});
  });
  assert.equal(rateStatus.hidden, false);
  assert.equal(input('purchaseUsd').disabled, false);
  assert.equal(byRow.get(77).value, '—');
  assert.equal(byRow.get(78).value, '0.00');
  assert.equal(byRow.get(28).value, '—');

  input('purchaseUsd').value = '12';
  form.listeners.change();
  await setImmediate();
  assert.equal(rateStatus.hidden, false);
  assert.deepEqual(payloads, [{purchaseUsd: 12}]);
});
