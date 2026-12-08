import assert from 'node:assert/strict';
import test from 'node:test';
import {selectPeriod, salesCorrectionPreview, shiftMonth, stockState, totalFor, usedSales} from '../../main/resources/static/js/stocuri-categorii.js';

test('sales displayed as stock consumption follow the source of the calculation', () => {
  const point = {actualSales: 0, projectedSales: 32, observedSales: 7, effectiveSales: 9, manualSales: 275};
  assert.equal(usedSales({...point, salesBasis: 'finalized'}), 0);
  assert.equal(usedSales({...point, salesBasis: 'observed'}), 9);
  for (const salesBasis of ['prorated', 'market_trend']) {
    assert.equal(usedSales({...point, salesBasis}), 32);
  }
  assert.equal(usedSales({salesBasis: 'unavailable', manualSales: 275}), null);
});

test('a total containing unknown values stays unknown, and a known zero stays zero', () => {
  const row = value => ({point: {stockEom: value}});
  assert.equal(totalFor([], 'stockEom'), null);
  assert.equal(totalFor([row(10), row(null)], 'stockEom'), null);
  assert.equal(totalFor([row(10), {point: undefined}], 'stockEom'), null);
  assert.equal(totalFor([row(-10), row(10)], 'stockEom'), 0);
});

test('a fixed total replaces previous adjustments, while each new adjustment starts from the saved total', () => {
  const point = {fixedMonthlySales: 47, baseMonthlySales: 47, salesAdjustment: 3, usedMonthlySales: 50};
  assert.equal(usedSales(point), 50);
  assert.equal(salesCorrectionPreview(point, 'adjust', 2), 52);
  assert.equal(salesCorrectionPreview(point, 'set', 47), 47);
  assert.equal(salesCorrectionPreview(point, 'set', 0), 0);
  assert.equal(salesCorrectionPreview(point, 'adjust', -51), null);
});

test('an adjustment applies to the automatic monthly demand and leaves finalized sales independent', () => {
  const point = {actualSales: 20, baseMonthlySales: 60, salesAdjustment: 0, usedMonthlySales: 60};
  assert.equal(salesCorrectionPreview(point, 'adjust', 3), 63);
  const corrected = {point: {...point, salesAdjustment: 3, usedMonthlySales: 63}};
  assert.equal(totalFor([corrected], 'actualSales'), 20);
  assert.equal(totalFor([corrected], 'usedSales'), 63);
  const clamped = {...point, salesAdjustment: -65, usedMonthlySales: 0};
  assert.equal(salesCorrectionPreview(clamped, 'adjust', 3), 0);
  assert.equal(salesCorrectionPreview(clamped, 'adjust', 7), 2);
  const missing = {baseMonthlySales: null, usedMonthlySales: null, salesAdjustment: 2};
  assert.equal(salesCorrectionPreview(missing, 'adjust', 1), null);
  const manual = {...point, forecastOverride: 85, usedMonthlySales: 85, salesAdjustment: 3};
  assert.equal(salesCorrectionPreview(manual, 'adjust', 2), 65);
  assert.equal(salesCorrectionPreview({...manual, baseMonthlySales: null}, 'adjust', 2), null);
});

test('month selection crosses year boundaries in either direction', () => {
  assert.equal(shiftMonth('2026-12', 1), '2027-01');
  assert.equal(shiftMonth('2026-01', -1), '2025-12');
});

test('the period uses both month limits and falls back to the default range for an invalid selection', () => {
  const report = {firstMonth: '2025-01', lastMonth: '2030-12', from: '2026-09', to: '2027-06'};
  const defaults = {from: report.from, to: report.to};
  assert.deepEqual(selectPeriod(null, report), defaults);
  assert.deepEqual(selectPeriod({from: '2026-13', to: '2027-01'}, report), defaults);
  assert.deepEqual(selectPeriod({from: '2027-01', to: '2026-12'}, report), defaults);
  assert.deepEqual(selectPeriod({from: '2024-12', to: '2031-02'}, report),
    {from: '2025-01', to: '2030-12'});
  assert.deepEqual(selectPeriod({from: '2031-01', to: '2031-06'}, report),
    {from: '2030-12', to: '2030-12'});
});

test('stock risk uses the unrounded balance and thirty days of demand in that calendar month', () => {
  assert.equal(stockState(30, 31, '2027-01'), 'low');
  assert.equal(stockState(30.01, 31, '2027-01'), 'available');
  assert.equal(stockState(30.1, 29, '2024-02'), 'available');
  assert.equal(stockState(30.1, 29, '2025-02'), 'low');
});

test('missing stock is unknown and zero or negative stock takes precedence over the demand rate', () => {
  for (const demand of [null, 0, 60]) {
    assert.equal(stockState(null, demand, '2026-12'), 'unknown');
    assert.equal(stockState(0, demand, '2026-12'), 'depleted');
    assert.equal(stockState(-0.2, demand, '2026-12'), 'deficit');
  }
  assert.equal(stockState(2, null, '2026-12'), 'available');
  assert.equal(stockState(2, 0, '2026-12'), 'available');
});
