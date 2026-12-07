import {GROUP_NAMES} from './stock-groups.js';
import {pageLink} from './importuri.js';

const API = '/app/stocuri';
const MONTH = /^\d{4}-(0[1-9]|1[0-2])$/;
const LOW_STOCK_DAYS = 30;
const formatUnits = new Intl.NumberFormat('ro-RO', {maximumFractionDigits: 2});
const formatMonth = new Intl.DateTimeFormat('ro-RO', {month: 'long', year: 'numeric', timeZone: 'UTC'});
const formatDay = new Intl.DateTimeFormat('ro-RO', {day: 'numeric', month: 'long', timeZone: 'UTC'});
const basisLabels = {
  finalized: 'Comenzi finalizate', prorated: 'Proiecție lunară', market_trend: 'Tendința pieței',
  observed: 'Vânzări verificate', unavailable: 'Date insuficiente'
};
const stockLabels = {employee: 'Inventar verificat', sheet: 'Stoc din foaie', estimated: 'Stoc calculat',
  unavailable: 'Date insuficiente'};

export function shiftMonth(month, offset) {
  const date = new Date(month + '-01T00:00:00Z');
  date.setUTCMonth(date.getUTCMonth() + offset);
  return date.toISOString().slice(0, 7);
}

export function usedSales(point) {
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

export function canEnterClosingStock(selected, asOf) {
  const end = new Date(shiftMonth(selected, 1) + '-01T00:00:00Z');
  end.setUTCDate(0);
  return asOf >= end.toISOString().slice(0, 10);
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

const sheetColumns = [
  ['usedSales', 'Vânzări'], ['imports', 'Importuri'], ['withdrawals', 'Retrageri'],
  ['offset', 'Corecții'], ['stockEom', 'Stoc final']
];

function editButton(product, point, text, label, className, action) {
  const button = element('button', text, className);
  button.type = 'button';
  button.dataset.pnk = product.pnk;
  button.dataset.month = point.month;
  button.setAttribute('aria-label', label + ' pentru ' + (product.name || product.pnk) + ' · ' + monthLabel(point.month));
  button.addEventListener('click', () => action(product, point));
  return button;
}

function receipt(cell, product, point, current, editors) {
  const canEdit = point && product.pnk && point.month >= current;
  const shipments = point?.shipments ?? [];
  if (point?.imports > 0) cell.dataset.import = 'true';
  if (canEdit || shipments.length || point?.imports) {
    const details = element('details', null, 'sc-import-details');
    const base = point.baseImports ?? point.plannedImports ?? point.sheetImports;
    details.append(element('summary', 'Intrări ' + units(point.imports) + ' buc.', 'sc-receipt'),
      element('small', (point.plannedImports != null ? 'Bază ajustată' : 'Bază din foaie') + ' · ' + units(base) + ' buc.'));
    if (canEdit) {
      details.append(editButton(product, point, 'Modifică baza', 'Modifică baza', 'sc-edit-base', editors.base));
    }
    for (const shipment of shipments) {
      const link = element('a', shipment.title + ' · ' + units(shipment.quantity) + ' buc.');
      link.href = pageLink(editors.group, shipment.id);
      details.append(link);
    }
    cell.append(details);
  } else if (cell.dataset.metric === 'imports') {
    cell.textContent = units(point?.imports);
  }
  if (canEdit) {
    cell.append(editButton(product, point, '+ Import', 'Adaugă un transport', 'sc-edit-import', editors.imports));
  }
}

function closing(cell, balance, sales, month) {
  const state = stockState(balance, sales, month);
  cell.dataset.stockState = state;
  cell.append(element('strong', units(balance), 'sc-stock-value'));
  const label = {unknown: 'Stoc necunoscut', depleted: 'Stoc epuizat', deficit: 'Deficit', low: 'Stoc redus'}[state];
  if (label) cell.append(element('small', label, 'sc-stock-note'));
}

function correction(cell, product, point, current, editOffset) {
  if (point && product.pnk && point.month <= current) {
    const hasCorrection = (point.offset ?? 0) !== 0 || point.offsetOverride != null;
    const label = hasCorrection ? 'Corecție ' + signedUnits(point.offset) : 'Corecție';
    cell.append(editButton(product, point, label, 'Modifică corecția', 'sc-edit-offset', editOffset));
  } else if (cell.dataset.metric === 'offset') {
    cell.textContent = signedUnits(point?.offset);
  }
}

function salesDetails(cell, point) {
  cell.append(element('strong', units(usedSales(point))),
    element('small', basisLabels[point?.salesBasis] || basisLabels.unavailable));
  if (point?.actualSales != null && point.salesBasis !== 'finalized') {
    cell.append(element('small', 'Finalizate · ' + units(point.actualSales)));
  }
  if (point?.manualSales != null) {
    cell.append(element('small', 'Plan din foaie (comparativ) · ' + units(point.manualSales), 'sc-comparison'));
  }
  if (point?.observedSales != null) {
    const day = point.observationSalesDate;
    const when = day ? ' la ' + formatDay.format(new Date(day + 'T00:00:00Z')) : '';
    cell.append(element('small', 'Verificat' + when + ' · ' + units(point.observedSales)));
    if (point.effectiveSales != null && point.effectiveSales !== point.observedSales) {
      cell.append(element('small', 'Cu actualizările ulterioare · ' + units(point.effectiveSales)));
    }
  }
}

function productCell(row, metric, product, month, point, current, sheet, editors) {
  const cell = row.insertCell();
  cell.dataset.metric = metric;
  cell.dataset.month = month;
  if (product.pnk) cell.dataset.pnk = product.pnk;
  if (metric === 'stockEom') {
    closing(cell, point?.stockEom, usedSales(point), month);
    if (sheet) {
      cell.append(element('small', stockLabels[point?.stockBasis] || stockLabels.unavailable));
      if (point?.openingStock != null) cell.append(element('small', 'Inventar la început · ' + units(point.openingStock)));
      if (point?.stockBasis !== 'estimated' && point?.calculatedClosingStock != null) {
        cell.append(element('small', 'Calculat · ' + units(point.calculatedClosingStock)));
      }
    } else {
      receipt(cell, product, point, current, editors);
      correction(cell, product, point, current, editors.offset);
    }
    if (product.pnk && point && month <= current) {
      cell.append(editButton(product, point, 'Valori reale', 'Valori reale', 'sc-edit', editors.observation));
    }
  } else if (metric === 'usedSales') {
    salesDetails(cell, point);
  } else if (metric === 'imports') {
    receipt(cell, product, point, current, editors);
  } else if (metric === 'offset') {
    correction(cell, product, point, current, editors.offset);
  } else {
    cell.textContent = units(point?.[metric]);
  }
}

function worksheet(report, months, sheet, editors) {
  const table = element('table', null, sheet ? 'sc-sheet' : 'sc-summary');
  table.append(element('caption', report.title + ' · stoc la sfârșitul lunii și intrări în bucăți', 'sc-accessible'));
  const cols = sheet ? sheetColumns : [['stockEom', 'Stoc final']];
  const current = report.asOf.slice(0, 7);
  const products = report.products.map(product => ({product, points: new Map(product.months.map(p => [p.month, p]))}));
  table.append(element('colgroup'));
  for (const month of months) {
    const group = element('colgroup');
    group.span = cols.length;
    table.append(group);
  }
  const header = table.createTHead();
  const monthRow = header.insertRow();
  const productHeading = element('th', 'Produs');
  if (!sheet) productHeading.append(element('small', 'Stoc final și intrări'));
  productHeading.scope = 'col';
  productHeading.rowSpan = sheet ? 2 : 1;
  productHeading.className = 'sc-sticky';
  monthRow.append(productHeading);
  const labels = sheet ? header.insertRow() : null;
  const totals = table.createTBody();
  totals.className = 'sc-totals';
  const indicators = [['marketUnits', 'Piață'], ['actualSales', 'Vânzări finalizate'],
    ['usedSales', 'Vânzări folosite în stoc'], ['imports', 'Intrări din importuri'], ['stockEom', 'Stoc la sfârșitul lunii']];
  const totalRows = indicators.map(([, title]) => {
    const row = totals.insertRow();
    const label = element('th', title, 'sc-sticky');
    label.scope = 'row';
    row.append(label);
    return row;
  });
  for (const month of months) {
    const rows = products.map(({points}) => ({point: points.get(month.month)}));
    const th = element('th', monthLabel(month.month));
    th.dataset.month = month.month;
    th.colSpan = cols.length;
    th.scope = 'colgroup';
    if (rows.some(({point}) => point?.imports > 0)) {
      th.dataset.import = 'true';
      th.append(element('small', 'Import'));
    }
    monthRow.append(th);
    if (labels) {
      for (const [, title] of cols) {
        const label = element('th', title);
        label.scope = 'col';
        labels.append(label);
      }
    }
    for (const [i, [key]] of indicators.entries()) {
      const cell = totalRows[i].insertCell();
      cell.dataset.month = month.month;
      cell.dataset.metric = key;
      cell.colSpan = cols.length;
      const value = key === 'marketUnits' ? month.marketUnits : totalFor(rows, key);
      if (key === 'stockEom') closing(cell, value, totalFor(rows, 'usedSales'), month.month);
      else cell.textContent = units(value);
      if (key === 'imports' && value > 0) cell.dataset.import = 'true';
    }
  }
  const body = table.createTBody();
  for (const {product, points} of products) {
    const row = body.insertRow();
    const name = element('th', product.name || product.pnk, 'sc-sticky');
    name.scope = 'row';
    name.append(element('small', [product.company, product.pnk].filter(Boolean).join(' · ')));
    if (product.withdrawn) name.append(element('small', 'Produs retras', 'sc-retired'));
    row.append(name);
    for (const {month} of months) {
      for (const [key] of cols) {
        productCell(row, key, product, month, points.get(month), current, sheet, editors);
      }
    }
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
                      render, values, changed, resetPrompt, refresh}) {
  let point, product, saving = false;
  function enableForm() {
    const locked = saving || !reload.hidden;
    for (const input of inputs) input.readOnly = locked;
    save.disabled = locked || !changed(point);
    reset.disabled = locked;
    cancel.disabled = saving;
  }
  async function closeAndRefresh() {
    dialog.close();
    await refresh(product.pnk, point.month);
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
  reload.addEventListener('click', closeAndRefresh);
  return (selectedProduct, selectedPoint, asOf) => {
    product = selectedProduct;
    point = selectedPoint;
    reload.hidden = true;
    message.textContent = '';
    message.removeAttribute('data-error');
    reset.hidden = !render(product, point, asOf);
    enableForm();
    dialog.showModal();
    inputs[0].focus();
  };
}

function contextLabel(product, month) {
  return [product.name, product.pnk, monthLabel(month)].filter(Boolean).join(' · ');
}

function setupObservations(find, endpoint, refresh) {
  const sales = find('scObservedSales'), stock = find('scCountedStock');
  return setupEditor({
    dialog: find('scObservation'), form: find('scObservationForm'), inputs: [sales, stock],
    save: find('scSaveObservation'), reset: find('scClearObservation'), cancel: find('scCancelObservation'),
    reload: find('scReloadObservation'), message: find('scObservationMessage'),
    endpoint: () => endpoint() + '/observations', refresh,
    resetPrompt: 'Ștergi valorile reale introduse pentru acest produs și această lună?',
    changed: point => (sales.value !== '' || stock.value !== '') &&
      (reading(sales) !== (point.observedSales ?? null) || reading(stock) !== (point.observedClosingStock ?? null)),
    values: remove => ({observedSales: remove ? null : reading(sales), observedClosingStock: remove ? null : reading(stock)}),
    render(product, point, asOf) {
      find('scObservationContext').textContent = contextLabel(product, point.month);
      sales.value = point.observedSales ?? '';
      stock.value = point.observedClosingStock ?? '';
      stock.disabled = !canEnterClosingStock(point.month, asOf);
      find('scSalesLabel').textContent = point.month === asOf.slice(0, 7)
        ? 'Vânzări finalizate verificate până azi (buc.)' : 'Vânzări finalizate verificate în lună (buc.)';
      find('scSalesHelp').textContent = 'Din comenzi finalizate în aplicație · ' + units(point.actualSales) +
        '. O valoare verificată devine baza calculului.';
      find('scStockHelp').textContent = stock.disabled ? 'Inventarul de închidere se poate introduce în ultima zi a lunii.'
        : 'Inventarul de închidere devine baza de stoc pentru luna următoare.';
      const stamp = new Date(point.observedAt);
      const when = point.observedAt && Number.isFinite(stamp.getTime()) ? stamp.toLocaleString('ro-RO', {timeZone: 'Europe/Bucharest'}) : '';
      find('scObservationAuthor').textContent = point.observedBy && when
        ? 'Ultima modificare · ' + point.observedBy + ' · ' + when : '';
      return point.observedSales != null || point.observedClosingStock != null;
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

function setupShipment(find, endpoint, getGroup, refresh) {
  const dialog = find('scShipmentDialog'), form = find('scShipmentForm');
  const qty = find('scShipmentQty'), save = find('scShipmentSave'), cancel = find('scShipmentCancel');
  const reference = find('scShipmentReference'), message = find('scShipmentMessage');
  let product, point, path, storageKey, pending, suggestion, opening = 0, saving = false;

  function updateForm() {
    qty.readOnly = saving || pending != null;
    reference.readOnly = qty.readOnly;
    save.disabled = saving || !Number.isSafeInteger(reading(qty)) || reading(qty) < 1;
    cancel.disabled = saving;
  }

  form.addEventListener('input', updateForm);
  cancel.addEventListener('click', () => dialog.close());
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

function setupOffset(find, endpoint, refresh) {
  const qty = find('scOffsetQty');
  return setupEditor({
    dialog: find('scOffsetDialog'), form: find('scOffsetForm'), inputs: [qty],
    save: find('scOffsetSave'), reset: find('scOffsetReset'), cancel: find('scOffsetCancel'),
    reload: find('scOffsetReload'), message: find('scOffsetMessage'),
    endpoint: () => endpoint() + '/offset', refresh,
    changed: point => Number.isSafeInteger(reading(qty)) && reading(qty) !== point.offsetOverride,
    values: remove => ({offsetOverride: remove ? null : reading(qty)}),
    render(product, point, asOf) {
      find('scOffsetContext').textContent = contextLabel(product, point.month);
      qty.value = point.offset ?? 0;
      find('scOffsetSource').textContent = 'Corecție din foaie · ' + signedUnits(point.sheetOffset) + ' buc.';
      const physical = point.stockBasis === 'employee' || point.stockBasis === 'sheet';
      const preview = find('scOffsetPreview');
      const anchor = find('scOffsetInventory');
      const label = point.month === asOf.slice(0, 7) ? 'Stoc estimat la sfârșitul lunii' : 'Stoc calculat la sfârșitul lunii';
      function updatePreview() {
        const proposed = reading(qty);
        const recalculated = Number.isSafeInteger(proposed) && point.calculatedClosingStock != null
          ? point.calculatedClosingStock - (point.offset ?? 0) + proposed : null;
        preview.textContent = label + ' · ' + units(recalculated) + ' buc.';
        anchor.textContent = '';
        if (physical && point.stockEom != null) {
          anchor.textContent = stockLabels[point.stockBasis] + ' · ' + units(point.stockEom) +
            ' buc. Acest inventar stabilește soldul de închidere și stocul inițial al lunii următoare.';
          if (recalculated != null) anchor.textContent += ' Diferență inventar minus calcul · ' +
            signedUnits(point.stockEom - recalculated) + ' buc.';
        }
      }
      qty.oninput = updatePreview;
      updatePreview();
      return point.offsetOverride != null;
    }
  });
}

export function overviewEnd(first, last) {
  const end = shiftMonth(first, 6);
  return end < last ? end : last;
}

function main() {
  const find = id => document.getElementById(id);
  const group = find('scGroup'), category = find('scCategory'), month = find('scMonth');
  const view = find('scView');
  const prev = find('scPrevious'), next = find('scNext'), retry = find('scRetry');
  const reportElement = find('scReport'), notice = find('scNotice');
  const query = new URLSearchParams(location.search);
  let entries = [], report = null, displayedMonth = '', controller;
  const endpoint = () => API + '/' + encodeURIComponent(group.value) + '/categories/' + encodeURIComponent(category.value);
  const refreshEditor = (selector, showImports = false) => async (pnk, selectedMonth) => {
    const scroll = find('scProducts').querySelector('.sc-table-wrap');
    const left = scroll?.scrollLeft || 0, top = scroll?.scrollTop || 0;
    await loadReport(displayedMonth, true, true);
    const grid = find('scProducts').querySelector('.sc-table-wrap');
    grid?.scrollTo(left, top);
    const button = grid?.querySelector(selector + '[data-pnk="' + CSS.escape(pnk) + '"][data-month="' + selectedMonth + '"]');
    if (button && showImports) button.closest('td').querySelector('.sc-import-details').open = true;
    button?.focus({preventScroll: true});
  };
  const edit = setupObservations(find, endpoint, refreshEditor('.sc-edit'));
  const addShipment = setupShipment(find, endpoint, () => group.value, refreshEditor('.sc-edit-import', true));
  const editBase = setupBase(find, endpoint, refreshEditor('.sc-edit-base', true));
  const editOffset = setupOffset(find, endpoint, refreshEditor('.sc-edit-offset'));
  find('scLowDays').textContent = LOW_STOCK_DAYS;
  view.value = query.get('view') === 'sheet' ? 'sheet' : 'summary';

  function setPeriodEnabled(enabled) {
    month.disabled = view.disabled = !enabled;
    prev.disabled = !enabled || month.value <= month.min;
    next.disabled = !enabled || month.value >= month.max;
  }

  function showNotice(message, retryAction) {
    notice.textContent = message;
    notice.toggleAttribute('data-error', Boolean(retryAction));
    retry.hidden = !retryAction;
    retry.onclick = retryAction || null;
  }

  function render(selected) {
    displayedMonth = selected;
    month.value = selected;
    setPeriodEnabled(true);
    const url = new URL(location.href);
    url.searchParams.set('group', group.value);
    url.searchParams.set('category', category.value);
    url.searchParams.set('month', selected);
    if (view.value === 'sheet') url.searchParams.set('view', 'sheet');
    else url.searchParams.delete('view');
    history.replaceState(null, '', url);
    const end = overviewEnd(selected, month.max);
    const months = report.months.filter(item => item.month >= selected && item.month <= end);
    find('scHeading').textContent = report.title;
    find('scRange').textContent = selected === end ? monthLabel(selected) : monthLabel(selected) + ' – ' + monthLabel(end);
    const monthNow = report.asOf.slice(0, 7);
    const coverage = find('scCoverage');
    coverage.hidden = selected > monthNow || (report.coverageStart != null && selected + '-01' >= report.coverageStart);
    if (!coverage.hidden) {
      coverage.textContent = report.coverageStart
        ? 'Istoricul comenzilor începe la ' + new Intl.DateTimeFormat('ro-RO', {timeZone: 'UTC'})
          .format(new Date(report.coverageStart + 'T00:00:00Z')) + '.'
        : 'Istoricul comenzilor pentru acest grup nu este disponibil.';
    }
    find('scImportRegister').href = pageLink(group.value);
    find('scProducts').replaceChildren(report.products.length ? worksheet(report, months, view.value === 'sheet', {
      observation: (product, point) => edit(product, point, report.asOf),
      group: group.value, imports: addShipment, base: editBase,
      offset: (product, point) => editOffset(product, point, report.asOf)
    })
      : element('p', 'Categoria nu conține produse pentru grupul ales.', 'sc-empty'));
    reportElement.hidden = false;
    showNotice('');
  }

  async function loadReport(preferredMonth, sameCategory = false, force = false) {
    if (!sameCategory) find('scShipmentConfirmation').replaceChildren();
    controller?.abort();
    const current = new AbortController();
    controller = current;
    retry.hidden = true;
    reportElement.hidden = true;
    setPeriodEnabled(false);
    showNotice('Se încarcă stocurile…');
    try {
      const path = endpoint();
      if (!sameCategory) {
        const data = await request(path, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
        month.min = report.firstMonth;
        month.max = report.lastMonth;
      }
      if (current.signal.aborted) return;
      const desired = MONTH.test(preferredMonth || '') ? preferredMonth : report.asOf.slice(0, 7);
      const selected = desired < month.min ? month.min : desired > month.max ? month.max : desired;
      const end = overviewEnd(selected, month.max);
      if (force || report.from > selected || report.to < end) {
        const params = new URLSearchParams({from: selected, to: end});
        const data = await request(path + '?' + params, {signal: current.signal});
        if (current.signal.aborted) return;
        report = data;
      }
      render(selected);
    } catch (error) {
      if (!current.signal.aborted) showNotice(error.message, () => loadReport(preferredMonth));
    }
  }

  function showGroup(preferredCategory, preferredMonth) {
    const choices = entries.filter(entry => entry.group === group.value).sort((a, b) => a.position - b.position);
    category.replaceChildren(...choices.map(entry => new Option(entry.title, entry.id)));
    if (choices.some(entry => String(entry.id) === preferredCategory)) category.value = preferredCategory;
    category.disabled = !choices.length;
    return loadReport(preferredMonth);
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
      await showGroup(query.get('category'), query.get('month'));
    } catch (error) {
      showNotice(error.message, init);
    }
  }
  group.addEventListener('change', () => showGroup(null, month.value));
  category.addEventListener('change', () => loadReport(month.value));
  month.addEventListener('change', () => {
    if (MONTH.test(month.value) && month.reportValidity()) loadReport(month.value, true);
    else month.value = displayedMonth;
  });
  view.addEventListener('change', () => render(displayedMonth));
  prev.addEventListener('click', () => loadReport(shiftMonth(displayedMonth, -1), true));
  next.addEventListener('click', () => loadReport(shiftMonth(displayedMonth, 1), true));
  window.addEventListener('pageshow', event => {
    if (event.persisted && report) loadReport(displayedMonth, true, true);
  });
  init();
}

if (typeof document !== 'undefined' && document.getElementById('stockCategories')) main();
