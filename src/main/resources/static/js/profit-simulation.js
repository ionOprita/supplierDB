import {fetchJSON} from './common.js';

const simulationEndpoint = '/app/profitCalculatorSimulation';

const inputGroups = [
  ['Vânzări', [
    ['salePrice', 'Preț vânzare cu TVA (RON/unit.)'],
    ['commissionRate', 'Comision eMAG (%)', 'percent'],
    ['monthlyUnits', 'Unități vândute estimate (unit./lună)', 'units']
  ]],
  ['Import și finanțare', [
    ['purchaseUsd', 'Preț achiziție (USD/unit.)'],
    ['freightUsd', 'Preț transport (USD/unit.)'],
    ['dutyRate', 'Cotă vamală (%)', 'percent'],
    ['importVatRate', 'Cotă TVA la import (%)', 'percent'],
    ['transportMethod', 'Metoda de transport', ['AIR', 'SEA', 'RAIL', 'TRUCK']],
    ['transitDays', 'Zile în tranzit'],
    ['depletionDays', 'Zile de la livrare până la epuizarea stocului'],
    ['capitalRate', 'Costul banilor pe lună (%)', 'percent'],
    ['inflationRate', 'Inflație pe lună (%)', 'percent']
  ]],
  ['Expediere și retururi', [
    ['fulfillment', 'De unde expediem', ['eMAG', 'Minulescu']],
    ['returnRate', 'Unități returnate și defecte (%)', 'percent'],
    ['refusalRate', 'Unități refuzate (%)', 'percent'],
    ['replacementRate', 'Unități înlocuite (%)', 'percent'],
    ['fbeProcessing', 'Procesare FBE (RON/unit., fără TVA)'],
    ['fbeReturn', 'Retur FBE (RON/unit., fără TVA)'],
    ['fbeWithdrawal', 'Retragere FBE (RON/unit., fără TVA)'],
    ['fbeStorage', 'Depozitare FBE (RON/unit., fără TVA)'],
    ['warehousePreparation', 'Pregătire colet depozit propriu (RON/unit., cu TVA)'],
    ['packing', 'Împachetare (RON/unit., fără TVA)'],
    ['courier', 'Curier (RON/colet, fără TVA)'],
    ['geniusShare', 'Comenzi Genius la Easybox (%)', 'percent'],
    ['geniusFee', 'Taxă Genius (RON/comandă, fără TVA)']
  ]],
  ['Bugete și costuri de operare', [
    ['emagAdsRate', 'Buget eMAG Ads (% din prețul de vânzare)', 'percent'],
    ['googleAds', 'Google Ads (RON/unit., fără TVA)'],
    ['socialAds', 'Social media Ads (RON/unit., fără TVA)'],
    ['reviews', 'Obținere recenzii (RON/unit., sumă plătită)'],
    ['eee', 'EEE (RON/unit., fără TVA)'],
    ['battery', 'Baterii (RON/unit., fără TVA)'],
    ['packaging', 'Ambalaje (RON/unit., fără TVA)'],
    ['sms', 'Expediere SMS (RON/unit., fără TVA)'],
    ['groupMonthlyUnits', 'Vânzări totale estimate ale grupului (unit./lună)', 'units'],
    ['monthlyAccounting', 'Contabilitate (RON/lună, sumă plătită)'],
    ['monthlyEmployees', 'Angajați (RON/lună)'],
    ['monthlyMiscellaneous', 'Diverse (RON/lună, fără TVA)'],
    ['monthlyInterest', 'Dobândă credit (RON/lună)']
  ]],
  ['TVA și impozite', [
    ['vatPayer', 'Plătitor de TVA', ['Da', 'Nu']],
    ['vatRate', 'Cotă TVA pentru vânzare și cheltuieli (%)', 'percent'],
    ['regime', 'Regim de impozitare', ['Venit', 'Profit']],
    ['turnoverVatRate', 'Cotă TVA de referință pentru impozitul pe venit (%)', 'percent'],
    ['incomeTaxRate', 'Impozit pe venit (%)', 'percent'],
    ['profitTaxRate', 'Impozit pe profit (%)', 'percent'],
    ['dividendTaxRate', 'Impozit pe dividende (%)', 'percent']
  ]]
];

const resultGroups = [
  ['Rezultate pe unitate', [
    [30, 'netProfit', 'Profit net pe unitate (RON)'],
    [31, 'margin', 'Marjă profit', 'percent'],
    [32, 'roi', 'ROI', 'percent'],
    [29, 'totalCost', 'Cost total pe unitate (RON)'],
    [28, 'exposure', 'Expunere pe unitate (RON)'],
    [27, 'cashRetained', 'Câți bani rămân pe unitate (RON)'],
    [17, 'averageStockDays', 'Durată medie în stoc (zile)', 'days']
  ]],
  ['Estimare lunară', [
    [36, 'monthlyExposure', 'Expunere lunară (RON)'],
    [37, 'monthlyProfit', 'Profit net lunar (RON)']
  ]],
  ['Calcul costuri (RON/unitate)', [
    [77, 'purchase', 'Cost achiziție'],
    [78, 'freight', 'Cost transport'],
    [79, 'importVat', 'TVA import'],
    [80, 'duty', 'Taxe vamale'],
    [83, 'refusal', 'Cost colete refuzate'],
    [84, 'defective', 'Cost produse defecte'],
    [85, 'replacement', 'Cost înlocuire'],
    [86, 'commission', 'Cost comision eMAG'],
    [87, 'preparation', 'Cost pregătire colet'],
    [88, 'storage', 'Cost depozitare colet'],
    [90, 'sms', 'Cost expediere SMS'],
    [91, 'accounting', 'Cost contabilitate'],
    [62, 'emagAds', 'Cost eMAG Ads (fără TVA)'],
    [92, 'ads', 'Cost total Ads'],
    [99, 'interest', 'Cost dobândă credit'],
    [100, 'turnoverTax', 'Impozit pe venit'],
    [101, 'netVat', 'TVA netă'],
    [104, 'pretaxProfit', 'Profit înainte de impozit'],
    [105, 'profitTax', 'Impozit pe profit'],
    [106, 'dividendTax', 'Impozit pe dividende']
  ]]
];

function finite(value) {
  return Number.isFinite(value) ? value : null;
}

function sum(...values) {
  return values.every(Number.isFinite) ? finite(values.reduce((a, b) => a + b, 0)) : null;
}

function difference(amount, deduction) {
  return sum(amount, Number.isFinite(deduction) ? -deduction : null);
}

function multiply(amount, factor) {
  return Number.isFinite(amount) && Number.isFinite(factor) ? finite(amount * factor) : null;
}

function divide(amount, divisor) {
  return Number.isFinite(amount) && Number.isFinite(divisor) && divisor > 0
    ? finite(amount / divisor) : null;
}

function applyRate(rate, amount) {
  return rate === 0 ? 0 : multiply(amount, rate);
}

function capitalCost(basis, monthlyRate, days, averageDaysPerMonth) {
  if (monthlyRate === 0) return 0;
  const months = divide(days, averageDaysPerMonth);
  if (months === null || !Number.isFinite(monthlyRate)) return null;
  return multiply(basis, Math.expm1(Math.log1p(monthlyRate) * months));
}

function positiveTax(taxableAmount, rate) {
  if (rate === 0 || (Number.isFinite(taxableAmount) && taxableAmount <= 0)) return 0;
  return multiply(taxableAmount, rate);
}

// Numeric rates are fractions. Missing operands are null and balances may be negative.
export function calculateSimulation(input, averageDaysPerMonth, usdToRonRate) {
  const gross = amount => multiply(amount, sum(1, input.vatRate));
  const purchase = input.purchaseUsd === 0 ? 0 : multiply(input.purchaseUsd, usdToRonRate);
  const freight = input.freightUsd === 0 ? 0 : multiply(input.freightUsd, usdToRonRate);
  const customsBase = sum(purchase, freight);
  const duty = applyRate(input.dutyRate, customsBase);
  const importVat = applyRate(input.importVatRate, sum(customsBase, duty));
  const exposure = sum(customsBase, duty, importVat);
  const averageStockDays = divide(input.depletionDays, 2);
  const transitBasis = input.transportMethod === 'AIR' ? customsBase
    : ['SEA', 'RAIL', 'TRUCK'].includes(input.transportMethod) ? purchase : null;
  const transitFinancing = capitalCost(transitBasis, input.capitalRate, input.transitDays, averageDaysPerMonth);
  const stockFinancing = capitalCost(exposure, input.capitalRate, averageStockDays, averageDaysPerMonth);
  const inflation = capitalCost(exposure, input.inflationRate,
    sum(input.transitDays, averageStockDays), averageDaysPerMonth);

  const fbe = input.fulfillment === 'eMAG';
  const warehouse = input.fulfillment === 'Minulescu';
  const fbePreparation = gross(input.fbeProcessing);
  const refusal = applyRate(input.refusalRate, fbePreparation);
  const preparation = fbe ? fbePreparation : warehouse ? finite(input.warehousePreparation) : null;
  const storage = fbe ? gross(input.fbeStorage) : warehouse ? 0 : null;
  const eee = gross(input.eee);
  const battery = gross(input.battery);
  const packaging = gross(input.packaging);
  const sms = gross(input.sms);
  const defectHandling = fbe ? sum(preparation, gross(input.fbeReturn), gross(input.fbeWithdrawal), storage)
    : preparation;
  const defectServices = sum(defectHandling, eee, battery, sms);
  const defective = applyRate(input.returnRate, sum(exposure, transitFinancing, stockFinancing, defectServices));
  const withdrawal = fbe ? finite(input.fbeWithdrawal) : warehouse ? 0 : null;
  const replacement = applyRate(input.replacementRate, gross(sum(withdrawal, input.packing, multiply(input.courier, 2))));
  const commission = applyRate(input.commissionRate, input.salePrice);
  const genius = applyRate(input.geniusShare, gross(input.geniusFee));

  const emagAds = applyRate(input.emagAdsRate, input.salePrice);
  const ads = gross(sum(emagAds, input.googleAds, input.socialAds));
  const accounting = divide(input.monthlyAccounting, input.groupMonthlyUnits);
  const employees = divide(input.monthlyEmployees, input.groupMonthlyUnits);
  const miscellaneous = gross(divide(input.monthlyMiscellaneous, input.groupMonthlyUnits));
  const interest = divide(input.monthlyInterest, input.groupMonthlyUnits);

  const profitRegime = input.regime === 'Profit';
  const turnoverRegime = input.regime === 'Venit';
  const turnoverTax = turnoverRegime ? applyRate(input.incomeTaxRate,
    sum(divide(input.salePrice, sum(1, input.turnoverVatRate)), input.courier)) : profitRegime ? 0 : null;
  const vatFraction = divide(input.vatRate, sum(1, input.vatRate));
  const creditableExpenses = sum(refusal, applyRate(input.returnRate, defectServices), replacement,
    preparation, storage, genius, sms, accounting, ads, eee, battery, packaging, miscellaneous);
  const netVat = input.vatPayer === 'Da'
    ? difference(applyRate(vatFraction, input.salePrice), sum(importVat, applyRate(vatFraction, creditableExpenses)))
    : input.vatPayer === 'Nu' ? 0 : null;

  const baseCost = sum(exposure, refusal, defective, replacement, commission, preparation, storage,
    genius, sms, accounting, ads, input.reviews, eee, battery, packaging, employees, miscellaneous,
    interest, turnoverTax, netVat);
  const pretaxProfit = difference(input.salePrice, baseCost);
  const profitTax = profitRegime ? positiveTax(pretaxProfit, input.profitTaxRate) : turnoverRegime ? 0 : null;
  const dividendTax = profitRegime ? positiveTax(difference(pretaxProfit, profitTax), input.dividendTaxRate)
    : turnoverRegime ? 0 : null;
  const totalCost = sum(baseCost, profitTax, dividendTax, transitFinancing, stockFinancing, inflation);
  const netProfit = difference(input.salePrice, totalCost);

  return {averageStockDays, purchase, freight, duty, importVat, exposure, refusal, defective, replacement,
    commission, preparation, storage, sms, accounting, emagAds, ads, interest, turnoverTax, netVat,
    pretaxProfit, profitTax, dividendTax, totalCost, netProfit,
    cashRetained: sum(netProfit, purchase, freight, transitFinancing, stockFinancing),
    margin: divide(netProfit, input.salePrice), roi: divide(netProfit, exposure),
    monthlyExposure: multiply(exposure, input.monthlyUnits), monthlyProfit: multiply(netProfit, input.monthlyUnits)};
}

const formats = {
  money: new Intl.NumberFormat('en-US', {minimumFractionDigits: 2, maximumFractionDigits: 2}),
  percent: new Intl.NumberFormat('en-US', {style: 'percent', maximumFractionDigits: 4}),
  days: new Intl.NumberFormat('en-US', {maximumFractionDigits: 4})
};

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function makeControl(fields, key, labelText, kind) {
  const control = element(Array.isArray(kind) ? 'select' : 'input');
  control.id = `simulation-${key}`;
  control.name = key;
  if (Array.isArray(kind)) {
    for (const value of ['', ...kind]) {
      const option = element('option', value || 'Alegeți');
      option.value = value;
      control.appendChild(option);
    }
  } else {
    control.type = 'number';
    control.inputMode = kind === 'units' ? 'numeric' : 'decimal';
    control.min = '0';
    control.step = kind === 'units' ? '1' : 'any';
    if (kind === 'percent') control.max = '100';
  }
  const label = element('label', labelText);
  label.htmlFor = control.id;
  const error = element('span');
  error.id = `${control.id}-error`;
  error.dataset.error = '';
  error.hidden = true;
  control.setAttribute('aria-describedby', error.id);
  const controlAndError = element('div');
  controlAndError.append(control, error);
  fields.append(label, controlAndError);
  return {key, kind, control, error};
}

function readControl({kind, control, error}) {
  if (Array.isArray(kind)) return control.value || null;
  const value = control.valueAsNumber;
  let message = '';
  if (control.validity.badInput) message = 'Introduceți un număr.';
  else if (control.value !== '') {
    if (!Number.isFinite(value) || value < 0) message = 'Introduceți un număr pozitiv sau zero.';
    else if (kind === 'percent' && value > 100) message = 'Introduceți un procent între 0 și 100.';
    else if (kind === 'units' && !Number.isSafeInteger(value)) message = 'Introduceți un număr întreg de unități.';
  }
  error.textContent = message;
  error.hidden = !message;
  control.setAttribute('aria-invalid', message ? 'true' : 'false');
  if (message) return undefined;
  return control.value === '' ? null : value;
}

function mountSimulation(form, results, status, retry, rateStatus) {
  const averageDaysPerMonth = Number(form.dataset.averageDaysPerMonth);
  const controls = inputGroups.flatMap(([title, fields]) => {
    const group = element('fieldset', null, 'card date-calcul-card');
    const grid = element('div', null, 'date-calcul-fields');
    group.append(element('legend', title), grid);
    form.appendChild(group);
    return fields.map(([key, label, kind]) => makeControl(grid, key, label, kind));
  });
  const outputs = resultGroups.flatMap(([title, rows]) => {
    const section = element('section', null, 'card date-calcul-card');
    const grid = element('div', null, 'date-calcul-fields');
    section.append(element('h2', title), grid);
    results.appendChild(section);
    return rows.map(([row, key, label, format = 'money']) => {
      const text = element('span', label);
      text.id = `simulation-result-label-${row}`;
      const output = element('output');
      output.dataset.sourceRow = row;
      output.setAttribute('aria-labelledby', text.id);
      output.setAttribute('aria-live', 'off');
      grid.append(text, output);
      return {key, output, format};
    });
  });

  let saved = {};
  let draft = {};
  let usdToRonRate = null;
  let loaded = false;
  let saving = false;
  let timer;
  const refresh = () => {
    draft = Object.fromEntries(controls.map(control => [control.key, readControl(control)]));
    const inputs = Object.fromEntries(controls.map(({key, kind}) => {
      const value = draft[key];
      return [key, value != null && kind === 'percent' ? value / 100 : value];
    }));
    const values = calculateSimulation(inputs, averageDaysPerMonth, usdToRonRate);
    for (const {key, output, format} of outputs) {
      const value = values[key];
      output.value = value === null ? '—' : formats[format].format(value === 0 ? 0 : value);
    }
  };
  const pending = () => Object.fromEntries(Object.entries(draft)
    .filter(([key, value]) => value !== undefined && value !== (saved[key] ?? null)));

  async function save() {
    clearTimeout(timer);
    timer = undefined;
    if (!loaded || saving) return;
    const changes = pending();
    if (Object.keys(changes).length === 0) {
      status.textContent = 'Simularea comună este salvată.';
      retry.hidden = true;
      return;
    }

    saving = true;
    status.textContent = 'Se salvează simularea comună…';
    retry.hidden = true;
    try {
      const response = await fetch(simulationEndpoint, {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(changes),
        keepalive: true
      });
      if (response.status !== 204) throw new Error('Save failed');
      Object.assign(saved, changes);
      status.textContent = 'Simularea comună este salvată.';
    } catch {
      status.textContent = 'Datele noi nu au putut fi salvate.';
      retry.hidden = false;
      return;
    } finally {
      saving = false;
    }
    if (timer === undefined && Object.keys(pending()).length) void save();
  }

  async function load() {
    retry.hidden = true;
    status.textContent = 'Se încarcă simularea comună…';
    for (const {control} of controls) control.disabled = true;
    try {
      const response = await fetchJSON(simulationEndpoint);
      if (!response || typeof response !== 'object' || Array.isArray(response)) throw new Error('Invalid response');
      const {usdToRonRate: rate, ...inputs} = response;
      usdToRonRate = Number.isFinite(rate) && rate > 0 ? rate : null;
      rateStatus.hidden = usdToRonRate !== null;
      for (const {key, control} of controls) {
        control.value = inputs[key] == null ? '' : String(inputs[key]);
        control.disabled = false;
      }
      saved = inputs;
      loaded = true;
      refresh();
      status.textContent = 'Datele se salvează automat pentru toți utilizatorii.';
    } catch {
      status.textContent = 'Simularea comună nu a putut fi încărcată.';
      retry.hidden = false;
    }
  }

  form.addEventListener('submit', event => {
    event.preventDefault();
    void save();
  });
  form.addEventListener('input', () => {
    refresh();
    clearTimeout(timer);
    if (loaded) timer = setTimeout(save, 350);
  });
  form.addEventListener('change', () => {
    refresh();
    void save();
  });
  retry.addEventListener('click', () => loaded ? save() : load());
  window.addEventListener('beforeunload', event => {
    if (saving || (loaded && Object.keys(pending()).length)) {
      if (!saving) void save();
      event.preventDefault();
      event.returnValue = '';
    }
  });
  refresh();
  void load();
}

if (typeof document !== 'undefined') {
  const form = document.getElementById('profitSimulationInputs');
  const results = document.getElementById('profitSimulationResults');
  const status = document.getElementById('profitSimulationStatus');
  const retry = document.getElementById('profitSimulationRetry');
  const rateStatus = document.getElementById('profitSimulationRateStatus');
  if (form && results && status && retry && rateStatus) mountSimulation(form, results, status, retry, rateStatus);
}
