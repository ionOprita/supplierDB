import assert from 'node:assert/strict';
import test from 'node:test';
import {compareProducts, dailyDetail, depletionMonthLabel, highDemandWarning} from '../../main/resources/static/js/stocuri-centralizator.js';

const asOf = '2026-03-01';
const detail = (status, earliest = null, latest = null) => dailyDetail({status, earliest, latest}, asOf);

test('the first negative closing month takes precedence over a temporary daily shortage', () => {
  const drill = {depletionMonth: '2027-10', monthlyCoverageComplete: true,
    depletion: {status: 'range', earliest: '2027-07-09', latest: '2027-10-04'}};
  assert.equal(depletionMonthLabel(drill), 'octombrie 2027');
  assert.equal(dailyDetail(drill.depletion, asOf),
    'Cu intrări târzii, prima epuizare ar fi pe 9 iulie 2027. Cu intrări timpurii, ar fi pe 4 octombrie 2027.');
  assert.equal(depletionMonthLabel({...drill, depletionMonth: null}), '—');
  assert.equal(depletionMonthLabel({depletionMonth: null, monthlyCoverageComplete: false}), 'Date insuficiente');
});

test('daily details distinguish a known day, a possible shortage and incomplete data', () => {
  assert.match(detail('date', '2026-03-10'), /10 martie\./);
  assert.match(detail('possible', '2027-01-01'), /1 ianuarie 2027.*evita/);
  assert.match(detail('range', '2026-12-30', '2027-01-02'), /30 decembrie.*2 ianuarie 2027/);
  assert.match(detail('covered'), /rămâne pozitiv/);
  assert.match(detail('unknown'), /Date insuficiente/);
});

test('products with the earliest possible shortages precede rows without a date', () => {
  const product = (name, earliest) => ({name, pnk: name, category: 'Test', depletion: {earliest}});
  const rows = [product('P10', null), product('P4', '2027-01-01'), product('P2', null),
    product('P3', '2026-12-29'), product('P1', '2026-12-29')];
  assert.deepEqual(rows.sort(compareProducts).map(row => row.name), ['P1', 'P3', 'P4', 'P2', 'P10']);
});

test('high-demand warnings are independent of the base depletion signal', () => {
  const warning = highDemandWarning({attention: false, highDemandAttention: true, highDemandDepletionMonth: '2027-10'});
  assert.equal(warning.state, 'risk');
  assert.match(warning.details, /octombrie 2027/);
  assert.equal(highDemandWarning({attention: false, highDemandAttention: false}).state, 'covered');
  assert.equal(highDemandWarning({attention: false}).state, 'unknown');
});
