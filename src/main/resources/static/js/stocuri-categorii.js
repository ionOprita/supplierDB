import {GROUP_NAMES} from './stock-groups.js';
import {pageLink} from './importuri.js';

const API = '/app/stocuri';
const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;
const LOW_STOCK_DAYS = 30;
const formatUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 2});
const formatWholeUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 0, signDisplay: 'negative'});
const formatStockInput = new Intl.NumberFormat('en', {maximumFractionDigits: 0, useGrouping: false, signDisplay: 'negative'});
const formatShare = new Intl.NumberFormat('ro-RO', {style: 'percent', maximumFractionDigits: 2});
const formatMonth = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});

export function shiftMonth(month, offset) {
  const date = new Date(month + '-01T00:00:00Z');
  date.setUTCMonth(date.getUTCMonth() + offset);
  return date.toISOString().slice(0, 7);
}

export function usedSales(point) {
  if (point && 'usedMonthlySales' in point) return point.usedMonthlySales;
  if (point?.salesBasis === 'observed') return point.effectiveSales;
  if (point?.salesBasis === 'finalized') return point.actualSales;
  return point?.projectedSales ?? null;
}

export function stockState(balance, monthlySales, month) {
  if (balance == null) return 'unknown';
  if (balance < 0) return 'deficit';
  if (balance === 0) return 'depleted';
  if (monthlySales > 0) {
    const [year, monthNumber] = month.split('-').map(Number);
    const daysInMonth = new Date(Date.UTC(year, monthNumber, 0)).getUTCDate();
    if (balance * daysInMonth <= monthlySales * LOW_STOCK_DAYS) return 'low';
  }
  return 'available';
}

// Only complete totals represent a category: an unknown stock balance is different from zero.
export function totalFor(rows, key) {
  const values = rows.map(({point}) => key === 'usedSales' ? usedSales(point) : point?.[key]);
  if (!values.length || values.some(value => value == null)) return null;
  return values.reduce((total, value) => total + Number(value), 0);
}

function units(value) {
  return value == null ? '—' : formatUnits.format(value);
}

function wholeUnits(value) {
  return value == null ? '—' : formatWholeUnits.format(value);
}

function signedUnits(value) {
  return value > 0 ? '+' + units(value) : units(value);
}

function monthLabel(month) {
  return formatMonth.format(new Date(month + '-01T00:00:00Z'));
}

function element(tag, value, className) {
  const node = document.createElement(tag);
  if (value != null) node.textContent = value;
  if (className) node.className = className;
  return node;
}

function editButton(product, point, text, label, className, action) {
  const button = element('button', text, className);
  button.type = 'button';
  button.dataset.pnk = product.pnk;
  button.dataset.month = point.month;
  button.title = label;
  button.setAttribute('aria-label', label + ' pentru ' + (product.name || product.pnk) + ' · ' + monthLabel(point.month));
  button.addEventListener('click', () => action(product, point));
  return button;
}

function receipt(cell, product, point, current, editable, editors) {
  const canEdit = editable && point && product.pnk && point.month >= current;
  const shipments = (point?.shipments ?? []).filter(shipment => shipment.quantity);
  if (point?.imports > 0) cell.dataset.import = 'true';
  if (point?.imports || shipments.length) {
    const details = element('details', null, 'sc-import-details');
    const base = point.baseImports ?? point.plannedImports ?? point.sheetImports;
    const caption = point.imports ? 'Intrări ' + units(point.imports) + ' buc.' : 'Transporturi';
    const summary = element('summary', caption, 'sc-receipt');
    summary.title = 'Vezi baza lunii și transporturile.';
    details.append(summary);
    if (base) {
      details.append(element('small', (point.plannedImports != null ? 'Bază ajustată' : 'Bază din foaie') + ' · ' + units(base) + ' buc.'));
    }
    if (canEdit) {
      details.append(editButton(product, point, 'Modifică baza', 'Modifică baza lunară de importuri', 'sc-edit-base', editors.base));
    }
    for (const shipment of shipments) {
      const link = element('a', shipment.title + ' · ' + units(shipment.quantity) + ' buc.');
      link.href = pageLink(editors.group, shipment.id);
      details.append(link);
    }
    cell.append(details);
  }
  if (canEdit) {
    cell.append(editButton(product, point, '+ Import', 'Adaugă un transport în registrul Importuri', 'sc-edit-import', editors.imports));
  }
}

function closing(cell, balance, sales, month, valueElement) {
  const state = stockState(balance == null ? null : Number(balance), sales, month);
  cell.dataset.stockState = state;
  cell.append(valueElement ?? element('strong', wholeUnits(balance), 'sc-stock-value'));
  const label = {unknown: 'Stoc necunoscut', depleted: 'Stoc epuizat', low: 'Stoc redus'}[state];
  if (label) {
    const note = element('small', label, 'sc-stock-note');
    if (state === 'low') note.title = 'Acoperă cel mult ' + LOW_STOCK_DAYS + ' de zile la ritmul vânzărilor din lună.';
    cell.append(note);
  }
}

function forecastLabel(point) {
  const {sales, multiplier, divisor, minimum} = point.forecastFormula;
  const estimate = wholeUnits(point.baseMonthlySales) + ' buc.';
  const label = element('small', 'Vânzări estimate · ' + estimate, 'sc-formula');
  const calculation = units(sales) + ' × ' + units(multiplier) + ' / ' + units(divisor);
  const formula = minimum == null ? calculation : 'max(' + calculation + ', ' + units(minimum) + ')';
  const method = point.salesBasis === 'prorated' ? 'Ritmul vânzărilor pe zile efective' : 'Evoluția pieței față de luna trecută';
  label.title = method + ' · ' + formula + ' ≈ ' + estimate;
  return label;
}

function productCell(row, product, month, point, current, detailed, editors) {
  const cell = row.insertCell();
  cell.dataset.metric = 'stockEom';
  cell.dataset.month = month;
  if (product.pnk) cell.dataset.pnk = product.pnk;
  const balance = point?.stockEom;
  const quantity = wholeUnits(point?.stockEomExact ?? balance);
  const canEdit = detailed && product.pnk && point;
  const value = canEdit && balance != null
    ? editButton(product, point, quantity, 'Modifică stocul final de ' + quantity + ' buc.',
      'sc-stock-value sc-edit-closing', editors.closing)
    : element('strong', quantity, 'sc-stock-value');
  value.title = canEdit && balance != null ? 'Stoc final · Apasă pentru a modifica.' : 'Stoc final';
  closing(cell, balance, usedSales(point), month, value);
  if (point?.closingAdjustment) cell.append(element('small', 'Stoc ajustat'));
  if (detailed && month <= current) {
    const actual = point?.actualSales == null ? '—' : units(point.actualSales) + ' buc.';
    cell.append(element('small', 'Vânzări finalizate · ' + actual));
  }
  if (detailed && point?.forecastFormula) cell.append(forecastLabel(point));
  receipt(cell, product, point, current, detailed, editors);
  if (detailed && (point?.fixedMonthlySales != null || point?.salesAdjustment)) {
    cell.append(element('small', 'Vânzări corectate · ' + wholeUnits(usedSales(point)) + ' buc.'));
  }
  if (canEdit && month <= current) {
    cell.append(editButton(product, point, 'Ajustează', 'Ajustează vânzările lunii', 'sc-edit', editors.correction));
  }
}

function worksheet(report, months, detailed, editors) {
  const table = element('table', null, 'sc-summary');
  table.append(element('caption', report.title + ' · stoc la sfârșitul lunii și intrări în bucăți', 'sc-accessible'));
  const current = report.asOf.slice(0, 7);
  const products = report.products.map(product => ({product, points: new Map(product.months.map(p => [p.month, p]))}));
  const monthRow = table.createTHead().insertRow();
  const productHeading = element('th', 'Produs', 'sc-sticky');
  productHeading.scope = 'col';
  monthRow.append(productHeading);

  const totals = table.createTBody();
  totals.className = 'sc-totals';
  totals.id = 'scMonthlyTotals';
  function totalRow(label, hint) {
    const row = totals.insertRow();
    const heading = element('th', label, 'sc-sticky');
    heading.scope = 'row';
    if (hint) heading.title = hint;
    row.append(heading);
    return row;
  }
  const market = totalRow('Piață', 'Volumul categoriei din „' + report.group + '. Stocuri”, rândul 3 (Tot. cat. sales/month).');
  const share = totalRow('Cota noastră de piață', 'Vânzări finalizate / piața lunii. ≈ indică estimarea din foaia de stocuri.');
  const stock = totalRow('Stoc total');
  for (const month of months) {
    const rows = products.map(({points}) => ({point: points.get(month.month)}));
    const th = element('th', monthLabel(month.month));
    th.dataset.month = month.month;
    th.scope = 'col';
    const incoming = totalFor(rows, 'imports');
    if (detailed && incoming) {
      const quantity = element('small', signedUnits(incoming) + ' buc.');
      quantity.title = 'Intrări din importuri';
      th.append(quantity);
    }
    monthRow.append(th);

    function totalCell(row, metric) {
      const cell = row.insertCell();
      cell.dataset.month = month.month;
      cell.dataset.metric = metric;
      return cell;
    }
    totalCell(market, 'marketUnits').textContent = units(month.marketUnits);
    const shareCell = totalCell(share, 'marketShare');
    const demand = totalFor(rows, 'usedSales');
    shareCell.textContent = '—';
    if (month.month > current) {
      if (month.sheetMarketShare != null) {
        shareCell.textContent = '≈ ' + formatShare.format(month.sheetMarketShare);
        shareCell.title = 'Estimare din foaia de stocuri · Marketshare';
      }
    } else if (report.coverageStart && report.coverageStart <= month.month + '-01' && month.marketUnits > 0) {
      const actual = totalFor(rows, 'actualSales');
      if (actual != null) {
        shareCell.textContent = formatShare.format(actual / month.marketUnits);
        shareCell.title = units(actual) + ' buc. finalizate / ' + units(month.marketUnits) + ' buc. în piață';
      }
    }
    const totalStock = 'stockTotalExact' in month ? month.stockTotalExact : totalFor(rows, 'stockEom');
    closing(totalCell(stock, 'stockEom'), totalStock, demand, month.month);
  }
  const body = table.createTBody();
  for (const {product, points} of products) {
    const row = body.insertRow();
    const name = element('th', product.name || product.pnk, 'sc-sticky');
    name.scope = 'row';
    if (product.pnk && product.name && product.pnk !== product.name) name.append(element('small', product.pnk));
    if (product.withdrawn) name.append(element('small', 'Produs retras', 'sc-retired'));
    row.append(name);
    for (const {month} of months) productCell(row, product, month, points.get(month), current, detailed, editors);
  }
  const wrapper = element('div', null, 'sc-table-wrap');
  wrapper.tabIndex = 0;
  wrapper.setAttribute('role', 'region');
  wrapper.setAttribute('aria-label', 'Tabel lunar pentru ' + report.title);
  wrapper.append(table);
  return wrapper;
}

async function request(path, options = {}) {
  const response = await fetch(path, {...options, headers: {Accept: 'application/json', ...options.headers}});
  if (response.redirected && new URL(response.url).pathname === '/') {
    throw new Error('Sesiunea a expirat. Autentifică-te din nou pentru a vedea stocurile.');
  }
  if (!response.ok) {
    const payload = await response.json().catch(() => ({}));
    const error = new Error(payload.error || 'Cererea nu a reușit (HTTP ' + response.status + ').');
    error.status = response.status;
    throw error;
  }
  return response.json();
}

function reading(input) {
  return input.value === '' ? null : input.valueAsNumber;
}

// Editors share the product/month revision so concurrent changes survive a stale form.
function setupEditor({dialog, form, inputs, save, reset, cancel, reload, message, endpoint,
                      render, values, changed, resetPrompt, refresh, checkUnconfirmed = false, reopenOnReload = false}) {
  let point, product, saving = false;
  function enableForm() {
    const locked = saving || !reload.hidden;
    for (const input of inputs) {
      if (input.tagName === 'SELECT') input.disabled = locked;
      else input.readOnly = locked;
    }
    save.disabled = locked || !changed(point);
    reset.disabled = locked;
    cancel.disabled = saving;
  }
  async function closeAndRefresh(reopen = false) {
    dialog.close();
    const button = await refresh(product.pnk, point.month);
    if (reopen) button?.click();
  }
  async function update(restoring) {
    if (saving || !reload.hidden) return;
    if (!restoring && (!form.reportValidity() || !changed(point))) return;
    if (restoring && resetPrompt && !window.confirm(resetPrompt)) return;
    saving = true;
    enableForm();
    message.removeAttribute('data-error');
    message.textContent = 'Se salvează…';
    try {
      await request(endpoint(), {
        method: 'PUT', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({pnk: product.pnk, month: point.month, revision: point.observationRevision ?? 0,
          ...values(restoring)})
      });
      await closeAndRefresh();
    } catch (error) {
      message.setAttribute('data-error', '');
      message.textContent = error.message;
      if (error.status === 409) reload.hidden = false;
      else if (checkUnconfirmed && (!error.status || error.status >= 500 || error.status === 408)) {
        reload.hidden = false;
        message.textContent = 'Salvarea nu a fost confirmată. Reîncarcă valorile salvate pentru a verifica rezultatul.';
      }
    } finally {
      saving = false;
      enableForm();
    }
  }
  form.addEventListener('submit', event => { event.preventDefault(); update(false); });
  form.addEventListener('input', enableForm);
  cancel.addEventListener('click', () => dialog.close());
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  reset.addEventListener('click', () => update(true));
  reload.addEventListener('click', () => closeAndRefresh(reopenOnReload));
  return (selectedProduct, selectedPoint) => {
    product = selectedProduct;
    point = selectedPoint;
    reload.hidden = true;
    message.textContent = '';
    message.removeAttribute('data-error');
    reset.hidden = !render(product, point);
    enableForm();
    dialog.showModal();
    inputs[0].focus();
  };
}

function contextLabel(product, month) {
  return [product.name, product.pnk, monthLabel(month)].filter(Boolean).join(' · ');
}

function setupClosingStock(find, endpoint, refresh) {
  const qty = find('scClosingQty');
  qty.addEventListener('focus', () => qty.select());
  let expectedStock;
  return setupEditor({
    dialog: find('scClosingDialog'), form: find('scClosingForm'), inputs: [qty],
    save: find('scClosingSave'), reset: find('scClosingReset'), cancel: find('scClosingCancel'),
    reload: find('scClosingReload'), message: find('scClosingMessage'), refresh,
    endpoint: () => endpoint() + '/closing-stock', checkUnconfirmed: true, reopenOnReload: true,
    resetPrompt: 'Anulezi ajustarea stocului pentru acest produs și această lună?',
    changed: () => Number.isSafeInteger(reading(qty)) && qty.value !== expectedStock && String(reading(qty)) !== expectedStock,
    values: remove => ({expectedStock, quantity: remove ? null : reading(qty)}),
    render(product, point) {
      find('scClosingContext').textContent = contextLabel(product, point.month);
      expectedStock = point.stockEomExact ?? String(point.stockEom);
      qty.value = formatStockInput.format(expectedStock);
      return point.closingAdjustment != null;
    }
  });
}

export function salesCorrectionPreview(point, operation, quantity) {
  if (!Number.isSafeInteger(quantity)) return null;
  if (operation === 'set') return quantity < 0 ? null : quantity;
  const base = point.baseMonthlySales ?? usedSales(point);
  if (base == null) return null;
  const result = base + (point.salesAdjustment ?? 0) + quantity;
  if (point.fixedMonthlySales != null && result < 0) return null;
  return Math.max(0, result);
}

function setupCorrections(find, endpoint, refresh) {
  const operation = find('scCorrectionOperation'), qty = find('scCorrectionQty');
  const label = find('scCorrectionLabel'), source = find('scCorrectionSource'), help = find('scCorrectionHelp');
  const preview = find('scCorrectionPreview');
  let point;

  function updatePreview() {
    const quantity = reading(qty);
    preview.textContent = '';
    if (!Number.isSafeInteger(quantity)) return;
    const result = salesCorrectionPreview(point, operation.value, quantity);
    if (result != null) {
      preview.textContent = 'Vânzări după ajustare · ' + wholeUnits(result) + ' buc.';
    } else if (point.fixedMonthlySales != null || operation.value === 'set') {
      preview.textContent = 'Totalul vândut trebuie să fie cel puțin zero.';
    } else {
      preview.textContent = 'Totalul va fi disponibil când există o bază de calcul.';
    }
  }

  function showOperation() {
    const setTotal = operation.value === 'set';
    qty.value = '';
    if (setTotal) qty.min = '0';
    else qty.removeAttribute('min');
    label.textContent = setTotal ? 'Total vândut în lună (buc.)' : 'Ajustare nouă a vânzărilor (± buc.)';
    help.textContent = setTotal
      ? 'Totalul introdus înlocuiește vânzările folosite pentru această lună și ajustările lor.'
      : 'Introdu doar diferența de adăugat sau de scăzut din totalul lunii.';
    preview.textContent = '';
  }

  operation.addEventListener('input', showOperation);
  qty.addEventListener('input', updatePreview);
  return setupEditor({
    dialog: find('scCorrectionDialog'), form: find('scCorrectionForm'), inputs: [qty, operation],
    save: find('scCorrectionSave'), reset: find('scCorrectionReset'), cancel: find('scCorrectionCancel'), checkUnconfirmed: true,
    reload: find('scCorrectionReload'), message: find('scCorrectionMessage'), refresh,
    endpoint: () => endpoint() + '/sales-correction',
    resetPrompt: 'Ștergi toate corectările de vânzări pentru acest produs și această lună? Vânzările vor fi calculate automat.',
    changed() {
      const value = reading(qty);
      if (!Number.isSafeInteger(value)) return false;
      if (operation.value === 'set') return value >= 0 && (value !== point.fixedMonthlySales || Boolean(point.salesAdjustment));
      return value !== 0 && (point.fixedMonthlySales == null || salesCorrectionPreview(point, 'adjust', value) != null);
    },
    values: remove => ({operation: remove ? 'clear' : operation.value, quantity: remove ? null : reading(qty)}),
    render(product, selectedPoint) {
      point = selectedPoint;
      find('scCorrectionContext').textContent = contextLabel(product, point.month);
      const base = point.baseMonthlySales ?? usedSales(point);
      const baseLabel = point.fixedMonthlySales != null ? 'Total lunar fix'
        : point.forecastFormula ? 'Estimare înainte de ajustare' : 'Vânzări înainte de ajustare';
      source.textContent = 'Vânzări finalizate eMAG · ' + units(point.actualSales) + ' buc.\n' +
        baseLabel + ' · ' + wholeUnits(base) + ' buc.';
      if (point.salesAdjustment) source.textContent += ' Ajustare cumulată · ' + signedUnits(point.salesAdjustment) +
        ' buc. Total folosit · ' + wholeUnits(usedSales(point)) + ' buc.';
      operation.value = 'set';
      showOperation();
      return point.fixedMonthlySales != null || Boolean(point.salesAdjustment) || point.observedSales != null;
    }
  });
}

function setupBase(find, endpoint, refresh) {
  const qty = find('scImportQty');
  return setupEditor({
    dialog: find('scImportDialog'), form: find('scImportForm'), inputs: [qty],
    save: find('scImportSave'), reset: find('scImportReset'), cancel: find('scImportCancel'),
    reload: find('scImportReload'), message: find('scImportMessage'),
    endpoint: () => endpoint() + '/planned-imports', refresh,
    changed: point => qty.value !== '' && Number.isSafeInteger(reading(qty)) && reading(qty) >= 0 &&
      reading(qty) !== point.plannedImports,
    values: remove => ({plannedImports: remove ? null : reading(qty)}),
    render(product, point) {
      find('scImportContext').textContent = contextLabel(product, point.month);
      qty.value = point.baseImports ?? point.plannedImports ?? point.sheetImports ?? '';
      find('scImportSource').textContent = 'Cantitate din foaie · ' + units(point.sheetImports) + ' buc.';
      return point.plannedImports != null;
    }
  });
}

function setupShipment(find, endpoint, getGroup, refresh, editBase) {
  const dialog = find('scShipmentDialog'), form = find('scShipmentForm');
  const qty = find('scShipmentQty'), save = find('scShipmentSave'), cancel = find('scShipmentCancel');
  const reference = find('scShipmentReference'), message = find('scShipmentMessage');
  const base = find('scShipmentBase');
  let product, point, path, storageKey, pending, suggestion, opening = 0, saving = false;

  function updateForm() {
    qty.readOnly = saving || pending != null;
    reference.readOnly = qty.readOnly;
    save.disabled = saving || !Number.isSafeInteger(reading(qty)) || reading(qty) < 1;
    cancel.disabled = saving;
    base.disabled = saving || pending != null;
  }

  form.addEventListener('input', updateForm);
  cancel.addEventListener('click', () => dialog.close());
  base.addEventListener('click', () => {
    dialog.close();
    editBase(product, point);
  });
  dialog.addEventListener('cancel', event => { if (saving) event.preventDefault(); });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving || save.disabled || !form.reportValidity()) return;
    saving = true;
    message.removeAttribute('data-error');
    message.textContent = 'Se salvează transportul…';
    updateForm();
    try {
      if (!pending) {
        pending = {pnk: product.pnk, month: point.month, quantity: reading(qty), requestId: crypto.randomUUID()};
        const custom = reference.value.trim();
        if (custom && custom !== suggestion) pending.reference = custom;
        sessionStorage.setItem(storageKey, JSON.stringify(pending));
      }
      const saved = await request(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(pending)});
      sessionStorage.removeItem(storageKey);
      pending = null;
      dialog.close();
      const link = element('a', 'Deschide dosarul');
      link.href = pageLink(getGroup(), saved.id);
      find('scShipmentConfirmation').replaceChildren('Import ' + saved.reference + ' creat · ', link);
      await refresh(product.pnk, point.month);
    } catch (error) {
      if (error.status >= 400 && error.status < 500 && error.status !== 408) {
        sessionStorage.removeItem(storageKey);
        pending = null;
      }
      message.setAttribute('data-error', '');
      message.textContent = pending
        ? 'Salvarea nu a fost confirmată. Apasă din nou „Salvează” pentru același transport.'
        : error.message;
    } finally {
      saving = false;
      updateForm();
    }
  });
  return async (selectedProduct, selectedPoint) => {
    const currentOpening = ++opening;
    product = selectedProduct;
    point = selectedPoint;
    base.hidden = Boolean(point.imports || point.shipments?.some(shipment => shipment.quantity));
    path = endpoint() + '/shipments';
    storageKey = path + '?' + new URLSearchParams({pnk: product.pnk, month: point.month});
    pending = JSON.parse(sessionStorage.getItem(storageKey));
    qty.value = pending?.quantity ?? '';
    suggestion = '';
    reference.value = pending?.reference ?? '';
    find('scShipmentContext').textContent = contextLabel(product, point.month);
    message.removeAttribute('data-error');
    message.textContent = pending ? 'Salvarea anterioară nu a fost confirmată. Apasă „Salvează” pentru a o verifica.' : '';
    updateForm();
    dialog.showModal();
    (pending ? save : qty).focus();
    if (!pending) {
      try {
        const next = await request(API + '/' + encodeURIComponent(getGroup()) + '/imports/next-reference');
        if (opening === currentOpening && dialog.open && !reference.value && !saving && !pending) {
          suggestion = next.reference;
          reference.value = suggestion;
        }
      } catch {
        // The server can still allocate the number at save time.
      }
    }
  };
}

export function selectPeriod(requested, report) {
  if (!MONTH.test(requested?.from) || !MONTH.test(requested?.to) || requested.from > requested.to) {
    return {from: report.from, to: report.to};
  }
  const clamp = value => value < report.firstMonth ? report.firstMonth : value > report.lastMonth ? report.lastMonth : value;
  return {from: clamp(requested.from), to: clamp(requested.to)};
}

function main() {
  const find = id => document.getElementById(id);
  const group = find('scGroup'), category = find('scCategory'), retry = find('scRetry');
  const fromInput = find('scFrom'), toInput = find('scTo');
  const reportElement = find('scReport'), notice = find('scNotice');
  const summaryToggle = find('scSummaryToggle');
  const summaryPreference = 'stocuri.categories.summaryExpanded';
  let summaryExpanded = true;
  try { summaryExpanded = window.localStorage.getItem(summaryPreference) !== 'false'; }
  catch { /* Use the default when browser storage is unavailable. */ }
  const query = new URLSearchParams(location.search);
  let preferredPeriod = {from: query.get('from'), to: query.get('to')};
  const legacyMonth = query.get('month');
  if (!preferredPeriod.from && !preferredPeriod.to && MONTH.test(legacyMonth)) {
    preferredPeriod = {from: legacyMonth, to: shiftMonth(legacyMonth, 6)};
  }
  let entries = [], report = null, displayedPeriod, controller;
  const endpoint = () => API + '/' + encodeURIComponent(group.value) + '/categories/' + encodeURIComponent(category.value);
  const refreshEditor = (selector, showImports = false) => async (pnk, selectedMonth) => {
    const scroll = find('scProducts').querySelector('.sc-table-wrap');
    const left = scroll?.scrollLeft || 0, top = scroll?.scrollTop || 0;
    if (!await loadReport(displayedPeriod, true, true)) return;
    const grid = find('scProducts').querySelector('.sc-table-wrap');
    grid?.scrollTo(left, top);
    const rowMonth = '[data-pnk="' + CSS.escape(pnk) + '"][data-month="' + selectedMonth + '"]';
    const button = grid?.querySelector(selector + rowMonth);
    const receipt = showImports && button?.closest('td')?.querySelector('.sc-import-details');
    if (receipt) receipt.open = true;
    button?.focus({preventScroll: true});
    return button;
  };
  const editClosing = setupClosingStock(find, endpoint, refreshEditor('.sc-edit-closing'));
  const edit = setupCorrections(find, endpoint, refreshEditor('.sc-edit'));
  const editBase = setupBase(find, endpoint, refreshEditor(':is(.sc-edit-base, .sc-edit-import)', true));
  const addShipment = setupShipment(find, endpoint, () => group.value, refreshEditor('.sc-edit-import', true), editBase);
  find('scLowStock').title = 'Cel mult ' + LOW_STOCK_DAYS + ' de zile de stoc la ritmul vânzărilor din lună.';

  function showNotice(message, retryAction) {
    notice.textContent = message;
    notice.toggleAttribute('data-error', Boolean(retryAction));
    retry.hidden = !retryAction;
    retry.onclick = retryAction || null;
  }

  function renderProducts() {
    const {from, to} = displayedPeriod;
    const months = report.months.filter(item => item.month >= from && item.month <= to);
    find('scProducts').replaceChildren(report.products.length ? worksheet(report, months, summaryExpanded, {
      closing: editClosing, correction: edit, group: group.value, imports: addShipment, base: editBase
    }) : element('p', 'Categoria nu conține produse pentru grupul ales.', 'sc-empty'));
    const totals = find('scMonthlyTotals');
    if (totals) totals.hidden = !summaryExpanded;
    summaryToggle.setAttribute('aria-expanded', String(summaryExpanded));
    summaryToggle.textContent = summaryExpanded ? 'View simplificat' : 'View detaliat';
    summaryToggle.title = summaryExpanded ? 'Consultă stocurile și intrările.' : 'Arată vânzările și totalurile și permite editarea.';
  }
  summaryToggle.addEventListener('click', () => {
    const scroll = find('scProducts').querySelector('.sc-table-wrap');
    summaryExpanded = !summaryExpanded;
    const left = scroll?.scrollLeft || 0, top = scroll?.scrollTop || 0;
    renderProducts();
    find('scProducts').querySelector('.sc-table-wrap')?.scrollTo(left, top);
    try { window.localStorage.setItem(summaryPreference, String(summaryExpanded)); }
    catch { /* Keep the choice for this page when browser storage is unavailable. */ }
  });

  function render(period) {
    displayedPeriod = period;
    const {from, to} = period;
    fromInput.value = from;
    toInput.value = to;
    fromInput.disabled = toInput.disabled = false;
    const url = new URL(location.href);
    url.searchParams.set('group', group.value);
    url.searchParams.set('category', category.value);
    url.searchParams.delete('month');
    url.searchParams.delete('view');
    url.searchParams.set('from', from);
    url.searchParams.set('to', to);
    history.replaceState(null, '', url);
    find('scHeading').textContent = report.title;
    const monthNow = report.asOf.slice(0, 7);
    const coverage = find('scCoverage');
    coverage.hidden = from > monthNow || (report.coverageStart != null && from + '-01' >= report.coverageStart);
    if (!coverage.hidden) {
      coverage.textContent = report.coverageStart
        ? 'Istoricul comenzilor începe la ' + new Intl.DateTimeFormat('ro-RO', {timeZone: 'UTC'})
          .format(new Date(report.coverageStart + 'T00:00:00Z')) + '.'
        : 'Istoricul comenzilor pentru acest grup nu este disponibil.';
    }
    renderProducts();
    reportElement.hidden = false;
    showNotice('');
  }

  async function loadReport(requested, sameCategory = false, force = false) {
    if (!sameCategory) find('scShipmentConfirmation').replaceChildren();
    controller?.abort();
    const current = new AbortController();
    controller = current;
    retry.hidden = true;
    reportElement.hidden = true;
    fromInput.disabled = toInput.disabled = true;
    showNotice('Se încarcă stocurile…');
    try {
      const path = endpoint();
      if (!sameCategory) {
        const data = await request(path, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
        fromInput.min = toInput.min = report.firstMonth;
        fromInput.max = toInput.max = report.lastMonth;
      }
      if (current.signal.aborted) return;
      const period = selectPeriod(requested, report);
      if (force || report.from > period.from || report.to < period.to) {
        const params = new URLSearchParams(period);
        const data = await request(path + '?' + params, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
      }
      render(period);
      return true;
    } catch (error) {
      if (!current.signal.aborted) showNotice(error.message, () => loadReport(requested));
    }
  }

  function showGroup(preferredCategory) {
    const choices = entries.filter(entry => entry.group === group.value).sort((a, b) => a.position - b.position);
    category.replaceChildren(...choices.map(entry => new Option(entry.title, entry.id)));
    if (choices.some(entry => String(entry.id) === preferredCategory)) category.value = preferredCategory;
    category.disabled = !choices.length;
    return loadReport(preferredPeriod);
  }

  async function init() {
    showNotice('Se încarcă lista de categorii…');
    try {
      entries = await request(API + '/categories');
      if (!entries.length) {
        showNotice('Nu există încă foi de categorie încărcate.');
        return;
      }
      const groups = [...new Set(entries.map(entry => entry.group))];
      group.replaceChildren(...groups.map(code => new Option(GROUP_NAMES[code] || code, code)));
      group.value = groups.includes(query.get('group')) ? query.get('group')
        : groups.includes('S') ? 'S' : groups[0];
      group.disabled = false;
      await showGroup(query.get('category'));
    } catch (error) {
      showNotice(error.message, init);
    }
  }
  group.addEventListener('change', () => showGroup(null));
  category.addEventListener('change', () => loadReport(preferredPeriod));
  function changePeriod(event) {
    const input = event.target;
    if (!MONTH.test(input.value) || !input.reportValidity()) {
      input.value = input === fromInput ? displayedPeriod.from : displayedPeriod.to;
      return;
    }
    if (fromInput.value > toInput.value) {
      if (input === fromInput) toInput.value = input.value;
      else fromInput.value = input.value;
    }
    preferredPeriod = {from: fromInput.value, to: toInput.value};
    loadReport(preferredPeriod, true);
  }
  fromInput.addEventListener('change', changePeriod);
  toInput.addEventListener('change', changePeriod);
  window.addEventListener('pageshow', event => {
    if (event.persisted && displayedPeriod) loadReport(displayedPeriod, true, true);
  });
  init();
}

if (typeof document !== 'undefined' && document.getElementById('stockCategories')) main();
