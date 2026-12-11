import {summaryRows, productHeaderRows, categoryRows, detailedOnlyRows} from './profit-calculator-layout.js';
import {overrideFields, overrideInputValue} from './profit-calculator-overrides.js';
import {pageLink} from './importuri.js';

const priceFormat = new Intl.NumberFormat('en-US', {minimumFractionDigits: 2, maximumFractionDigits: 2});
const percentFormat = new Intl.NumberFormat('en-US', {style: 'percent', maximumFractionDigits: 4});
const quantityFormat = new Intl.NumberFormat('en-US', {maximumFractionDigits: 0});
const stockNumberFormat = new Intl.NumberFormat('en-US', {maximumFractionDigits: 4});
const fieldsByRow = new Map(overrideFields.map(field => [field.row, field]));
const percentageRows = new Set([53, 54, 55, 76]);
const lotReferenceRows = new Map([[10, 'previous'], [12, 'current'], [20, 'next']]);
const stockFields = new Map([
  [11, stock => stock.previous?.method], [13, stock => stock.current?.method],
  [14, stock => stock.transitDays], [15, stock => stock.daysSinceDelivery],
  [16, stock => stock.daysUntilDepletion], [17, stock => stock.averageDaysInStock],
  [18, stock => stock.current?.quantity], [19, stock => stock.remainingUnits],
  [21, stock => stock.next?.method], [22, stock => stock.nextDaysSinceDelivery],
  [23, stock => stock.next?.quantity]
]);
const monthlyExposureHint = "Last month's gross units sold valued at the current unit import cost, including any overrides.";
const calculatedFields = new Map([[26, 'effectiveSalePriceRon'], [28, 'exposurePerUnitRon'],
  [35, 'previousMonthGrossUnits'], [36, 'previousMonthExposureRon'], [49, 'purchaseCostRon'],
  [50, 'transportCostRon'], [51, 'importVatCostRon'], [52, 'customsDutyCostRon'],
  [53, 'returnRate'], [54, 'refusalRate'], [55, 'replacementRate'],
  [56, 'warehousePreparationCostRon'],
  [57, 'fbeProcessingCostRon'], [58, 'fbeReturnCostRon'], [59, 'fbeWithdrawalCostRon'], [60, 'fbeDisposalCostRon'],
  [64, 'socialMediaAdsCostRon'],
  [75, 'effectiveSalePriceRon'], [76, 'effectiveCommissionRate'], [77, 'purchaseCostRon'],
  [78, 'transportCostRon'], [79, 'importVatCostRon'], [80, 'customsDutyCostRon'],
  [81, 'transitFinancingCostRon'], [82, 'postDeliveryFinancingCostRon'],
  [83, 'refusalCostRon'], [84, 'defectiveProductCostRon'], [85, 'replacementCostRon'],
  [86, 'commissionCostRon'], [87, 'parcelPreparationCostRon'], [88, 'storageCostRon'],
  [89, 'geniusCostRon'], [91, 'accountingCostPerUnitRon'], [97, 'employeeCostPerUnitRon'],
  [98, 'miscellaneousCostPerUnitRon'],
  [100, 'turnoverTaxCostRon'], [101, 'vatCostRon'], [102, 'inflationCostRon'], [105, 'profitTaxCostRon'],
  [106, 'dividendTaxCostRon']]);

function cell(tag, className, text) {
  const element = document.createElement(tag);
  element.className = className;
  if (text != null) element.textContent = text;
  return element;
}

function checkbox(checked, label) {
  const element = document.createElement('input');
  element.type = 'checkbox';
  element.checked = checked;
  element.disabled = true;
  element.setAttribute('aria-label', label);
  return element;
}

function populateMetric(value, definition, product, vendorGroup) {
  if (product.retracted === true || typeof product.pnk !== 'string' || !product.pnk.trim()) return;
  const row = definition.sourceRow;
  const stock = product.calculated?.stock;
  const lot = stock?.[lotReferenceRows.get(row)];
  if (lotReferenceRows.has(row)) {
    if (!lot?.reference) return;
    if (lot.id && vendorGroup) {
      const link = document.createElement('a');
      link.textContent = lot.reference;
      link.href = pageLink(vendorGroup, lot.id, product.pnk);
      link.title = 'Open import dossier';
      value.appendChild(link);
    } else {
      value.textContent = lot.reference;
    }
  } else if (stockFields.has(row)) {
    const metric = stock && stockFields.get(row)(stock);
    if (typeof metric === 'string') value.textContent = metric;
    else if (Number.isFinite(metric)) value.textContent = stockNumberFormat.format(metric);
  } else if (row === 48 && typeof product.emagSalePriceRon === 'number'
      && Number.isFinite(product.emagSalePriceRon)) {
    value.textContent = priceFormat.format(product.emagSalePriceRon);
  } else {
    const amount = product.calculated?.[calculatedFields.get(row)];
    if (row === 35) {
      if (Number.isSafeInteger(amount) && amount > 0) value.textContent = quantityFormat.format(amount);
    } else if (typeof amount === 'number' && Number.isFinite(amount)) {
      value.textContent = (percentageRows.has(row) ? percentFormat : priceFormat).format(amount);
    }
  }
}

/** Populate identity and the confirmed database-backed fields; other metrics remain blank. */
export function renderCategoryTable(products = [], options = {}) {
  const summary = document.getElementById('profitCategorySummaryBody');
  const head = document.getElementById('profitCategoryHead');
  const body = document.getElementById('profitCategoryBody');
  if (!summary || !head || !body) return;
  const controls = [];
  const metrics = new Map();
  const detailedRows = [];
  let summaryExposure;
  summary.replaceChildren();
  head.replaceChildren();
  body.replaceChildren();

  for (const definition of summaryRows) {
    const row = document.createElement('tr');
    row.dataset.sourceRow = definition.sourceRow;
    const label = cell('th', 'profit-category-label', definition.label);
    label.scope = 'row';
    row.appendChild(label);
    const value = cell('td', 'profit-category-value', definition.sourceRow === 2 ? options.category : null);
    if (definition.sourceRow === 4) {
      summaryExposure = value;
      label.title = monthlyExposureHint;
      value.textContent = Number.isFinite(options.previousMonthExposureRon)
        ? priceFormat.format(options.previousMonthExposureRon) : '';
    }
    row.appendChild(value);
    summary.appendChild(row);
  }

  for (const definition of productHeaderRows) {
    const row = document.createElement('tr');
    row.dataset.sourceRow = definition.sourceRow;
    const label = cell('th', 'profit-category-label', definition.label);
    label.scope = 'row';
    row.appendChild(label);
    for (const product of products) {
      const value = cell(definition.sourceRow === 7 ? 'th' : 'td', 'profit-category-value');
      value.dataset.productCode = product.productCode;
      if (definition.sourceRow === 7) {
        value.scope = 'col';
        value.textContent = product.name ?? '';
      } else if (definition.sourceRow === 8) {
        value.textContent = product.pnk ?? '';
      } else if (definition.sourceRow === 9) {
        value.appendChild(checkbox(product.retracted === true,
          `${definition.label} ${product.name || product.pnk || product.productCode}`));
      }
      row.appendChild(value);
    }
    head.appendChild(row);
  }

  for (const definition of categoryRows) {
    const row = document.createElement('tr');
    row.dataset.sourceRow = definition.sourceRow;
    if (detailedOnlyRows.has(definition.sourceRow)) {
      row.hidden = options.simplified === true;
      detailedRows.push(row);
    }
    if (definition.kind === 'spacer') row.className = 'profit-category-spacer';
    if (definition.kind === 'note') row.className = 'profit-category-note';
    const label = cell('th', 'profit-category-label');
    label.scope = 'row';
    if (definition.sourceRow === 36) label.title = monthlyExposureHint;
    if (definition.section) {
      label.appendChild(cell('span', 'profit-category-section', definition.section));
    }
    if (definition.label) label.appendChild(cell('span', '', definition.label));
    row.appendChild(label);
    for (const product of products) {
      const value = cell('td', 'profit-category-value');
      value.dataset.productCode = product.productCode;
      const field = fieldsByRow.get(definition.sourceRow);
      if (field) {
        const input = document.createElement(field.choices ? 'select' : 'input');
        input.className = 'profit-override-input';
        input.dataset.field = field.key;
        input.dataset.productCode = product.productCode;
        input.setAttribute('aria-label', `${field.label} ${product.name || product.pnk || product.productCode}`);
        if (field.choices) {
          for (const choice of ['', ...field.choices]) {
            const option = document.createElement('option');
            option.value = choice;
            option.textContent = choice || 'Use default';
            input.appendChild(option);
          }
        } else {
          input.type = 'text';
          input.inputMode = 'decimal';
          input.placeholder = 'Use default';
          input.autocomplete = 'off';
        }
        input.value = options.getOverrideValue?.(product, field)
          ?? overrideInputValue(field, product.overrides?.[field.key]);
        input.disabled = options.saving === true;
        input.addEventListener(field.choices ? 'change' : 'input', () =>
          options.onOverrideInput?.(product.productCode, field, input.value));
        controls.push({productCode: product.productCode, field, input, cell: value});
        value.appendChild(input);
      } else {
        populateMetric(value, definition, product, options.vendorGroup);
        if (!metrics.has(product.productCode)) metrics.set(product.productCode, []);
        metrics.get(product.productCode).push({definition, cell: value});
      }
      row.appendChild(value);
    }
    body.appendChild(row);
  }
  return {
    controls,
    setSimplified(simplified) {
      for (const row of detailedRows) row.hidden = simplified;
    },
    refreshInputs(drafts) {
      for (const control of controls) {
        const state = drafts.fieldState(control.productCode, control.field);
        control.cell.classList.toggle('is-dirty', state.dirty);
        control.input.setCustomValidity(state.error || '');
        control.input.setAttribute('aria-invalid', state.error ? 'true' : 'false');
        control.input.title = state.error || '';
      }
    },
    setDisabled(disabled) { for (const control of controls) control.input.disabled = disabled; },
    updateMetrics(nextProducts, previousMonthExposureRon, unavailableRows = new Map()) {
      if (summaryExposure) {
        summaryExposure.textContent = Number.isFinite(previousMonthExposureRon)
          ? priceFormat.format(previousMonthExposureRon) : '';
      }
      for (const product of nextProducts) {
        for (const metric of metrics.get(product.productCode) || []) {
          metric.cell.replaceChildren();
          if (!unavailableRows.get(product.productCode)?.has(metric.definition.sourceRow)) {
            populateMetric(metric.cell, metric.definition, product, options.vendorGroup);
          }
        }
      }
    }
  };
}
