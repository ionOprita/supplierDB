import {fetchJSON} from './common.js';
import {downloadCsvFromTable, sanitizeFileNamePart} from './table-common.js';
import {createInfoTooltip} from './info-tooltip.js';
import {createPerformanceColumnControls} from './product-performance-columns.js';

const numberFormats = {
  integer: new Intl.NumberFormat('en-US', {maximumFractionDigits: 0}),
  decimal: new Intl.NumberFormat('en-US', {minimumFractionDigits: 2, maximumFractionDigits: 2}),
  percent: new Intl.NumberFormat('en-US', {style: 'percent', minimumFractionDigits: 2, maximumFractionDigits: 2})
};
const dateFormat = new Intl.DateTimeFormat('en-GB', {
  day: '2-digit', month: 'short', year: '2-digit', timeZone: 'UTC'
});
const periodDateFormat = new Intl.DateTimeFormat('en-GB', {
  day: '2-digit', month: 'short', year: 'numeric', timeZone: 'UTC'
});
const captureDayFormat = new Intl.DateTimeFormat('en-GB', {
  day: 'numeric', month: 'short', timeZone: 'UTC'
});
const captureFormat = new Intl.DateTimeFormat('en-GB', {
  day: '2-digit', month: 'short', year: 'numeric', hour: '2-digit', minute: '2-digit',
  timeZone: 'Europe/Bucharest', hour12: false
});
const campaignSource = 'eMAG campaign API';

export function normalizePerformancePeriod(value) {
  return value === '30days' || value === 'month' ? '30days' : '14days';
}

function parsePerformanceDate(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return null;
  const date = new Date(`${value}T00:00:00Z`);
  return Number.isNaN(date.getTime()) || date.toISOString().slice(0, 10) !== value ? null : date;
}

export function formatPerformanceValue(value, type) {
  if (value == null || value === '') return '—';
  if (type === 'date') {
    const date = parsePerformanceDate(value);
    return date ? dateFormat.formatToParts(date)
        .map(part => part.type === 'month' ? part.value.slice(0, 3) : part.value).join('') : '—';
  }
  if (type === 'reviewSummary') {
    const {count, averageRating} = value;
    if (!Number.isSafeInteger(count) || count < 0) return '—';
    const reviews = count === 1 ? 'review' : 'reviews';
    const rating = Number.isFinite(averageRating) ? `${numberFormats.decimal.format(averageRating)} ★` : '—';
    return `${numberFormats.integer.format(count)} ${reviews} · ${rating}`;
  }
  const formatter = numberFormats[type];
  if (formatter) return typeof value === 'number' && Number.isFinite(value) ? formatter.format(value) : '—';
  return String(value);
}

export function formatPerformancePeriod(period) {
  const start = parsePerformanceDate(period?.startDate);
  const end = parsePerformanceDate(period?.endDate);
  if (!start || !end || start > end) return '—';
  return `${periodDateFormat.format(start)} - ${periodDateFormat.format(end)}${period.provisional ? ' (in progress)' : ''}`;
}

function validReportPeriod(period, mode) {
  const start = parsePerformanceDate(period?.startDate);
  const end = parsePerformanceDate(period?.endDate);
  if (!start || !end || typeof period.provisional !== 'boolean') return false;
  const days = 1 + (end - start) / 86400000;
  if (days < 1 || days !== period.windowDays) return false;
  const fortnight = mode === '14days';
  return period.provisional ? days <= (fortnight ? 14 : 31) : days === (fortnight ? 14 : 30);
}

function lateCaptureLabel(provenance) {
  if (provenance?.quality !== 'estimated' || !['eMAG offers snapshot', campaignSource].includes(provenance.source)) return '';
  const date = parsePerformanceDate(provenance.sourceDate);
  return date ? `Estimated · captured ${captureDayFormat.format(date)}` : '';
}

function formatCaptureTime(value) {
  if (typeof value !== 'string' || !/(?:Z|[+-]\d{2}:\d{2})$/.test(value) || Number.isNaN(Date.parse(value))) return null;
  return `${captureFormat.format(new Date(value))} (Romania)`;
}

function visitsDescription(row) {
  if (row.period.provisional) {
    return `${formatPerformancePeriod(row.period)}. ${row.visitsReason || 'eMAG provides rolling 14-day and 30-day visits counters. Period-to-date product Clicks are unavailable.'}`;
  }
  const provenance = row.cellProvenance?.clicks;
  const lateCapture = lateCaptureLabel(provenance);
  if (!lateCapture && (row.visitsStatus === 'estimated' || provenance?.quality === 'estimated')) {
    return 'Estimated total eMAG visits, including paid and organic traffic. The historical source window may differ from the displayed report window; see the source and calculation below.';
  }
  const captured = formatCaptureTime(row.visitsCapturedAt) || 'unavailable';
  const availability = row.visitsStatus === 'ambiguous'
    ? 'Multiple matching offers: visits cannot be attributed to one offer.'
    : row.visitsStatus === 'missing' || row.values?.clicks == null
      ? 'Visits are unavailable. — means unknown, not zero.' : 'The eMAG dashboard counts visits from paid and organic traffic.';
  const reason = lateCapture ? '' : row.visitsReason || '';
  return `${availability} ${reason} Rolling ${row.period.windowDays}-day counter; the displayed window is approximate because eMAG does not expose its exact cutoff. Snapshot: ${row.visitsSnapshotDate || 'unavailable'}. Captured: ${captured}.`.replace(/ {2,}/g, ' ');
}

function conversionDescription(row, column) {
  if (row.period.provisional) return `Product conversion requires period-to-date product Clicks. ${visitsDescription(row)}`;
  const formula = column.description || 'Ordered units / Clicks × 100 for the selected account and period. Finalized units are counted on finalization and storned units are deducted on the storno date.';
  let availability = '';
  if (row.values?.conversion == null) {
    availability = row.values?.clicks != null && row.values.clicks <= 0
      ? 'Conversion requires a positive number of Clicks; — is not 0%.'
      : row.values?.orders == null
        ? 'Ordered units are unavailable; — is not 0%.'
        : 'Conversion is unavailable because Clicks could not be determined; — is not 0%.';
  }
  return `${formula} ${availability} ${visitsDescription(row)}`.replace(/ {2,}/g, ' ');
}

function performanceDescription(row) {
  if (row.period.provisional) {
    return `${formatPerformancePeriod(row.period)}. ${row.performanceReason || 'The classification is available only after the period closes.'}`;
  }
  const provenance = row.cellProvenance?.performance;
  if (provenance?.source === campaignSource) {
    const type = row.performanceType ? ` Type: ${row.performanceType}.` : '';
    return `The ${campaignSource} reported this classification on ${provenance.sourceDate}. eMAG does not specify its rating window.${type}`;
  }
  if (lateCaptureLabel(provenance)) {
    return `eMAG 30-day classification observed on ${provenance.sourceDate}.${row.performanceType ? ` Type: ${row.performanceType}.` : ''}`;
  }
  if (row.performanceStatus === 'estimated' || provenance?.quality === 'estimated') {
    return `Historical eMAG 30-day classification. It was observed on ${row.performanceSnapshotDate || row.cellProvenance?.performance?.sourceDate || 'an unavailable date'}, which may differ from this period end date; it is not a separate 14-day classification.`;
  }
  const availability = row.performanceStatus === 'ambiguous'
    ? 'Multiple matching offers prevent a reliable performance classification.'
    : row.performanceStatus === 'missing' || row.values?.performance == null
      ? 'No performance classification is available for this period end date.'
      : 'The dashboard reports the eMAG 30-day classification, including for 14-day rows.';
  return `${availability} ${row.performanceReason || ''} Snapshot: ${row.performanceSnapshotDate || 'unavailable'}.${row.performanceType ? ` Type: ${row.performanceType}.` : ''}`.replace(/ {2,}/g, ' ');
}

function provenanceDescription(provenance) {
  if (provenance.quality === 'partial' && provenance.source === 'eMAG sales events') {
    return `Incomplete eMAG sales data. ${provenance.method}`;
  }
  const quality = provenance.quality === 'estimated' ? `${lateCaptureLabel(provenance) || 'Estimated history'}.` : 'Partial data; this value does not cover the complete report window.';
  return [quality,
    provenance.source && `Source: ${provenance.source}.`,
    provenance.sourceDate && `Source date: ${provenance.sourceDate}.`,
    provenance.sourceWindowDays != null && `Source window: ${provenance.sourceWindowDays} days.`,
    provenance.method && `Method: ${provenance.method.replace(/\.$/, '')}.`,
    provenance.details,
    provenance.sourceUrl && `Source URL: ${provenance.sourceUrl}`
  ].filter(Boolean).join(' ');
}

function describeProvenance(cell, row, column) {
  const provenance = row.cellProvenance?.[column.key];
  if (!provenance || !['estimated', 'partial'].includes(provenance.quality)) return;
  cell.classList.add(provenance.quality === 'estimated' ? 'pp-estimated' : 'pp-partial');
  const label = lateCaptureLabel(provenance);
  if (label) cell.dataset.captureLabel = label;
  cell.title = [cell.title, provenanceDescription(provenance)].filter(Boolean).join(' ');
  // A derived conversion must retain the specific source of its estimated Clicks input.
  if (column.key === 'conversion' && !label && row.cellProvenance?.clicks?.quality === 'estimated') {
    cell.title += ` Clicks input: ${provenanceDescription(row.cellProvenance.clicks)}`;
  }
  cell.setAttribute('aria-label', `${cell.textContent}. ${column.label}. ${cell.title}`);
}

export function visiblePerformanceRows(rows, showEverything) {
  return showEverything ? rows : rows.slice(-20);
}

function describeColumn(element, column, includeValue = false) {
  if (typeof column.description !== 'string' || !column.description.trim()) return;
  element.title = column.description;
  element.setAttribute('aria-label',
    `${includeValue ? `${element.textContent}. ` : ''}${column.label}. ${column.description}`);
}

export function initProductPerformance() {
  const byId = suffix => document.getElementById(`productPerformance${suffix}`);
  const head = byId('Head');
  const body = byId('Body');
  const wrap = byId('Wrap');
  const status = byId('Status');
  const retry = byId('Retry');
  const download = byId('DownloadCsv');
  const table = byId('Table');
  const vendorSelect = byId('VendorSelect');
  const productSelect = byId('ProductSelect');
  const reportErrors = byId('Errors');
  const errorSummary = byId('ErrorSummary');
  const errorList = byId('ErrorList');
  const help = createInfoTooltip({document, prefix: 'productPerformance',
    label: 'About report periods and data quality', sections: [
      {title: 'Offer data',
        text: 'The Marketplace API supplies stock and prices for each seller. Sales Price includes VAT. The campaign API supplies performance ratings for eligible offers. The report keeps dashboard history for dates without API snapshots. Product conversion uses Clicks from the dashboard.'},
      {title: 'Product reviews',
        text: 'Reviews received counts reviews published for the selected product variant during the dates shown, using Romanian time. Each star rating from those reviews has equal weight in Average rating. Lifetime reviews includes all reviews published through the end of the row, using the latest stored rating for each review. A count of 0 means no reviews were found for the covered dates. The average stays blank when there are no star ratings. Review fields stay blank when collection has yet to cover the period. For an in-progress row, the cell details and CSV show when reviews were last collected.'},
      {title: 'Estimated history — yellow cells',
        text: 'If a closing-day snapshot is missing, the report checks the following day’s capture separately for Clicks and performance ratings. The cell shows its capture date. The visits window shifts by one day, and ratios using those Clicks are estimates too. For Google Sheets history, rolling 30-day totals are scaled by 14/30 for 14-day rows, assuming uniform activity, and used unchanged for 30-day rows. Stock, price and classification observations keep their source values. Cell details and CSV retain the source date and calculation.'},
      {title: 'Partial data — ◐',
        text: 'Only part of the reporting window has native data. The value covers the available observations; it is not a complete-period total. Missing values (—) are different from known zeroes.'},
      {title: 'In-progress period',
        text: 'The last row runs from the day after the last close through today in Romania. It appears when the product has recorded data for that interval. Ordered units, sales and Ads can change as more data arrives. Stock is the latest recorded quantity, and Sales Price averages the available daily prices. Product Clicks and the ratios that need them stay blank because eMAG provides only rolling counters. The performance rating stays blank until the period closes. In monthly mode, the open row starts on the first of the month, and the closed row covers the 30 days ending at month-end.'}
    ]});
  byId('InfoHost').appendChild(help.wrap);
  let vendors = [];
  let currentVendor = null;
  let currentProduct = null;
  let requestVersion = 0;
  let retryAction = loadOptions;
  let columns = [];
  let currentGroups = [];
  let periodMode = normalizePerformancePeriod(new URLSearchParams(window.location.search).get('period'));
  let showEverything = false;
  const chooser = byId('Columns');
  const layout = createPerformanceColumnControls({
    table, wrap, chooser, summary: byId('ColumnsSummary'), groupsHost: byId('ColumnGroups'),
    reset: byId('ResetColumns'), redraw() {
      renderHeaders(currentGroups);
      renderRows(currentRows);
    }
  });

  function renderProduct(product) {
    byId('Pnk').textContent = product.pnk || '—';
    const link = byId('Link');
    link.hidden = true;
    link.removeAttribute('href');
    try {
      const url = new URL(product.url);
      if (url.protocol === 'https:' || url.protocol === 'http:') {
        link.href = url.href;
        link.hidden = false;
      }
    } catch { /* A product without a URL still has useful period metrics. */ }
    byId('Product').hidden = false;
  }

  function renderHeaders(groups) {
    layout.beginHeaders();
    head.replaceChildren();
    table.querySelectorAll('colgroup').forEach(group => group.remove());
    columns = groups.flatMap(group => {
      const firstVisible = group.columns.find(column => layout.visible(column.key) && column.key !== 'period');
      return group.columns.map(column => ({...column, group: group.key, groupLabel: group.label,
        groupStart: column === firstVisible}));
    });
    const groupRow = document.createElement('tr');
    groupRow.className = 'pp-group-row';
    const columnRow = document.createElement('tr');
    columnRow.className = 'pp-column-row';

    for (const group of groups) {
      const visible = group.columns.filter(column => layout.visible(column.key));
      if (!visible.length) continue;
      const colgroup = document.createElement('colgroup');
      table.insertBefore(colgroup, head);
      function addWidthControl(header, column) {
        const col = document.createElement('col');
        colgroup.appendChild(col);
        layout.addHandle(header, col, column, group.label);
      }
      const period = group.columns.find(column => column.key === 'period');
      if (period) {
        const header = document.createElement('th');
        header.scope = 'col';
        header.rowSpan = 2;
        header.className = 'pp-week';
        const controls = document.createElement('div');
        controls.className = 'pp-period-controls';

        const periodSelect = document.createElement('select');
        periodSelect.className = 'pp-period-select';
        periodSelect.setAttribute('aria-label', 'Performance period');
        for (const [value, label] of [['14days', '14 days'], ['30days', '30 days']]) {
          const option = document.createElement('option');
          option.value = value;
          option.textContent = label;
          periodSelect.appendChild(option);
        }
        periodSelect.value = periodMode;
        periodSelect.addEventListener('change', () => {
          periodMode = normalizePerformancePeriod(periodSelect.value);
          updateSelectionUrl();
          // Period metrics and ratios are aggregated together on the server.
          load();
        });

        const everythingLabel = document.createElement('label');
        everythingLabel.className = 'pp-everything-label';
        const everything = document.createElement('input');
        everything.type = 'checkbox';
        everything.checked = showEverything;
        everything.addEventListener('change', () => {
          showEverything = everything.checked;
          renderRows(currentRows);
          updateStatus(currentRows);
        });
        everythingLabel.append(everything, document.createTextNode('Show everything'));
        controls.append(periodSelect, everythingLabel);
        header.appendChild(controls);
        addWidthControl(header, period);
        groupRow.appendChild(header);
      }
      const metrics = visible.filter(column => column.key !== 'period');
      if (metrics.length) {
        const header = document.createElement('th');
        const label = document.createElement('span');
        label.textContent = group.label;
        label.className = 'pp-group-label';
        header.appendChild(label);
        header.scope = 'colgroup';
        header.colSpan = metrics.length;
        header.dataset.group = group.key;
        header.className = 'pp-group-start';
        groupRow.appendChild(header);
      }
      metrics.forEach((column, index) => {
        const header = document.createElement('th');
        header.scope = 'col';
        header.textContent = column.label;
        if (column.key === 'clicks') {
          header.title = 'The eMAG dashboard counts visits from paid and organic traffic for a closed rolling window. Hover over a cell for its capture time or the reason it is blank.';
        }
        describeColumn(header, column);
        header.dataset.group = group.key;
        header.dataset.type = column.type;
        if (index === 0) header.classList.add('pp-group-start');
        if (numberFormats[column.type]) header.classList.add('numeric');
        addWidthControl(header, column);
        columnRow.appendChild(header);
      });
    }
    head.append(groupRow, columnRow);
    layout.updateWidths();
  }

  let currentRows = [];

  function renderErrors(errors) {
    errorList.replaceChildren();
    reportErrors.hidden = !errors.length;
    reportErrors.open = false;
    if (!errors.length) {
      errorSummary.textContent = '';
      table.removeAttribute('aria-describedby');
      return;
    }
    errorSummary.textContent = `Partial report: ${errors.length} data ${errors.length === 1 ? 'issue' : 'issues'}. Affected metrics are shown as —.`;
    table.setAttribute('aria-describedby', 'productPerformanceErrorSummary');
    for (const error of errors) {
      const item = document.createElement('li');
      const matchTypes = Array.isArray(error.matchTypes) && error.matchTypes.length
        ? error.matchTypes.join(', ') : 'none';
      item.textContent = `Campaign ${error.campaignId} · Adset ${error.adsetId} · Report date ${error.reportDate} · Match types: ${matchTypes}. ${error.message || ''}`;
      errorList.appendChild(item);
    }
  }

  function renderRows(rows) {
    currentRows = rows;
    body.replaceChildren();
    const fragment = document.createDocumentFragment();
    for (const row of visiblePerformanceRows(rows, showEverything)) {
      const tr = document.createElement('tr');
      const reviewsAsOf = formatCaptureTime(row.reviewFetchedAt);
      for (const column of columns) {
        const isPeriod = column.key === 'period';
        const cell = document.createElement(isPeriod ? 'th' : 'td');
        cell.textContent = isPeriod
          ? formatPerformancePeriod(row.period)
          : (['stock', 'salesPrice'].includes(column.key) && row.values?.[column.key] === '???'
              ? '???' : formatPerformanceValue(row.values?.[column.key], column.type));
        if (isPeriod) {
          cell.scope = 'row';
          cell.className = 'pp-week';
        } else {
          if (numberFormats[column.type]) cell.classList.add('numeric');
          if (column.groupStart) cell.classList.add('pp-group-start');
        }
        cell.dataset.type = column.type;
        describeColumn(cell, column, true);
        if (reviewsAsOf && ['reviews', 'rating', 'lifetimeReviews'].includes(column.key)) {
          cell.title = [cell.title, `Review data as of ${reviewsAsOf}.`].filter(Boolean).join(' ');
          cell.setAttribute('aria-label', `${cell.textContent}. ${column.label}. ${cell.title}`);
        }
        if (['stock', 'salesPrice'].includes(column.key) && row.values?.[column.key] === '???') {
          cell.title = column.key === 'salesPrice'
            ? 'Multiple matching offers in a daily snapshot for this period'
            : 'Multiple matching offers in the latest daily snapshot';
          cell.setAttribute('aria-label', cell.title);
        }
        if (column.key === 'clicks') {
          if (row.visitsStatus === 'ambiguous') cell.textContent = '???';
          else if (row.visitsStatus === 'missing') cell.textContent = '—';
          cell.title = visitsDescription(row);
          cell.setAttribute('aria-label', `${cell.textContent}. ${cell.title}`);
        }
        if (column.key === 'conversion') {
          cell.title = conversionDescription(row, column);
          cell.setAttribute('aria-label', `${cell.textContent}. Conv. ${cell.title}`);
        }
        if (column.key === 'total_clicks_share' && row.period.provisional) {
          cell.title = `Ads click share requires period-to-date product Clicks. ${visitsDescription(row)}`;
          cell.setAttribute('aria-label', `${cell.textContent}. ${column.label}. ${cell.title}`);
        }
        if (row.period.provisional && row.values?.[column.key] == null
            && (column.key.endsWith('_tacos') || column.key === 'total_sales_share')) {
          cell.title = 'This ratio requires recorded Ads inputs, saved Ads reports for every date in the in-progress period, and positive Total Sales excluding VAT.';
          cell.setAttribute('aria-label', `${cell.textContent}. ${column.label}. ${cell.title}`);
        }
        if (column.key === 'performance') {
          if (row.performanceStatus === 'ambiguous') cell.textContent = '???';
          else if (row.performanceStatus === 'missing') cell.textContent = '—';
          cell.title = performanceDescription(row);
          cell.setAttribute('aria-label', `${cell.textContent}. Perform. ${cell.title}`);
        }
        describeProvenance(cell, row, column);
        cell.hidden = !layout.visible(column.key);
        tr.appendChild(cell);
      }
      fragment.appendChild(tr);
    }
    body.appendChild(fragment);
  }

  function updateStatus(rows) {
    const visibleRows = visiblePerformanceRows(rows, showEverything);
    if (!visibleRows.length) {
      status.textContent = `No ${periodMode === '14days' ? '14-day' : '30-day'} product performance data available.`;
      retry.hidden = false;
      return;
    }
    const first = formatPerformancePeriod(visibleRows[0].period);
    const lastRow = visibleRows[visibleRows.length - 1];
    const last = formatPerformancePeriod(lastRow.period);
    const noun = 'period';
    const coverage = lastRow.period.provisional && Object.values(lastRow.cellProvenance || {})
      .find(source => source.quality === 'partial' && source.source === 'Native eMAG daily reports');
    const latestAdDate = parsePerformanceDate(coverage?.sourceDate);
    const coverageText = latestAdDate ? ` Latest saved Ads report for the in-progress period was ${periodDateFormat.format(latestAdDate)}.` : '';
    status.textContent = `${visibleRows.length} ${visibleRows.length === 1 ? noun : `${noun}s`} · ${first} – ${last}.${coverageText} Scroll horizontally for all advertising groups.`;
  }

  function fillSelect(select, items, emptyLabel, key, label) {
    select.replaceChildren();
    if (!items.length) {
      const option = document.createElement('option');
      option.value = '';
      option.textContent = emptyLabel;
      select.appendChild(option);
    } else {
      for (const item of items) {
        const option = document.createElement('option');
        option.value = item[key];
        option.textContent = label(item);
        select.appendChild(option);
      }
    }
    select.disabled = !items.length;
  }

  function clearReport() {
    download.disabled = true;
    chooser.open = false;
    chooser.hidden = true;
    byId('Product').hidden = true;
    currentRows = [];
    help.dismiss();
    body.replaceChildren();
    renderErrors([]);
    wrap.hidden = true;
  }

  function updateSelectionUrl() {
    const url = new URL(window.location.href);
    if (currentVendor) url.searchParams.set('vendorId', currentVendor.vendorId);
    else url.searchParams.delete('vendorId');
    if (currentProduct) url.searchParams.set('productCode', currentProduct.productCode);
    else url.searchParams.delete('productCode');
    url.searchParams.set('period', periodMode);
    window.history.replaceState(window.history.state, '', `${url.pathname}${url.search}${url.hash}`);
  }

  function selectVendor(vendorId, requestedProductCode) {
    ++requestVersion;
    currentVendor = vendors.find(vendor => vendor.vendorId === vendorId) || null;
    const products = currentVendor?.products || [];
    currentProduct = products.find(product => product.productCode === requestedProductCode) || products[0] || null;
    vendorSelect.value = currentVendor?.vendorId || '';
    fillSelect(productSelect, products, currentVendor ? 'No products for this vendor' : 'Select a vendor first', 'productCode', product => {
      const name = product.name || product.productCode;
      const identifier = product.pnk || product.productCode;
      return name === identifier ? name : `${name} — ${identifier}`;
    });
    productSelect.value = currentProduct?.productCode || '';
    updateSelectionUrl();
    clearReport();
    if (currentProduct) return load();
    status.textContent = currentVendor ? 'No products found for this vendor.' : 'No vendors available.';
    retryAction = loadOptions;
    retry.hidden = false;
    retry.disabled = false;
    wrap.setAttribute('aria-busy', 'false');
  }

  async function loadOptions() {
    const version = ++requestVersion;
    retryAction = loadOptions;
    clearReport();
    fillSelect(vendorSelect, [], 'Loading vendors…', 'vendorId');
    fillSelect(productSelect, [], 'Select a vendor first', 'productCode');
    retry.hidden = true;
    retry.disabled = true;
    wrap.setAttribute('aria-busy', 'true');
    status.textContent = 'Loading vendors and products…';
    try {
      const data = await fetchJSON('/app/productPerformanceOptions');
      if (version !== requestVersion) return;
      if (!Array.isArray(data.vendors)) throw new Error('Invalid product options response');
      vendors = data.vendors;
      fillSelect(vendorSelect, vendors, 'No vendors available', 'vendorId', vendor => {
        const name = vendor.name || vendor.account || vendor.vendorId;
        return vendor.account && vendor.account !== name ? `${name} (${vendor.account})` : name;
      });
      const params = new URLSearchParams(window.location.search);
      const requestedVendor = params.get('vendorId')?.toLowerCase();
      const vendor = vendors.find(item => item.vendorId === requestedVendor)
        || vendors.find(item => item.vendorId === data.defaultVendorId) || vendors[0];
      return selectVendor(vendor?.vendorId, params.get('productCode'));
    } catch (error) {
      if (version !== requestVersion) return;
      fillSelect(vendorSelect, [], 'Vendors unavailable', 'vendorId');
      fillSelect(productSelect, [], 'Products unavailable', 'productCode');
      status.textContent = 'Unable to load vendors and products. Please try again.';
      retry.hidden = false;
      console.error('Product performance options request failed.', error);
    } finally {
      if (version === requestVersion) {
        retry.disabled = false;
        wrap.setAttribute('aria-busy', 'false');
      }
    }
  }

  async function load() {
    if (!currentVendor || !currentProduct) return;
    const version = ++requestVersion;
    const params = new URLSearchParams({vendorId: currentVendor.vendorId,
      productCode: currentProduct.productCode, period: periodMode});
    retryAction = load;
    clearReport();
    retry.hidden = true;
    retry.disabled = true;
    wrap.setAttribute('aria-busy', 'true');
    status.textContent = 'Loading product performance…';
    try {
      const data = await fetchJSON(`/app/productPerformance?${params.toString()}`);
      if (version !== requestVersion) return;
      if (!Array.isArray(data.groups) || !data.groups.length || !Array.isArray(data.rows)) {
        throw new Error('Invalid product performance response');
      }
      if (data.rows.some(row => !validReportPeriod(row.period, periodMode)
          || !['available', 'missing', 'ambiguous', 'estimated'].includes(row.visitsStatus))) {
        throw new Error('Invalid product performance period');
      }
      renderProduct(data.product || {});
      renderErrors(Array.isArray(data.errors) ? data.errors : []);
      currentGroups = data.groups;
      layout.showGroups(currentGroups);
      renderHeaders(currentGroups);
      table.setAttribute('aria-label', `${periodMode === '14days' ? '14-day' : '30-day'} product and advertising performance`);
      wrap.setAttribute('aria-label', `${periodMode === '14days' ? '14-day' : '30-day'} product performance; scroll to view all advertising groups`);
      renderRows(data.rows);
      wrap.hidden = false;
      layout.updateWidths();
      updateStatus(data.rows);
      download.disabled = !data.rows.length;
    } catch (error) {
      if (version !== requestVersion) return;
      status.textContent = 'Unable to load product performance. Please try again.';
      retry.hidden = false;
      console.error('Product performance request failed.', error);
    } finally {
      if (version === requestVersion) {
        retry.disabled = false;
        wrap.setAttribute('aria-busy', 'false');
      }
    }
  }

  download.addEventListener('click', () => {
    if (download.disabled || wrap.hidden || !currentVendor || !currentProduct) return;
    // The full metric list and body cells include columns hidden in the on-screen table.
    const exportTable = document.createElement('table');
    const header = document.createElement('tr');
    for (const column of columns) {
      const cell = document.createElement('th');
      cell.textContent = column.key === 'period' ? 'Period'
        : column.group === 'overview' ? column.label : `${column.groupLabel} - ${column.label}`;
      header.appendChild(cell);
    }
    const metadata = [
      ['Period start', row => row.period.startDate],
      ['Period end', row => row.period.endDate],
      ['Window days', row => row.period.windowDays],
      ['Provisional', row => row.period.provisional],
      ['Visits snapshot date', row => row.visitsSnapshotDate],
      ['Visits captured at', row => row.visitsCapturedAt],
      ['Visits status', row => row.visitsStatus],
      ['Visits reason', row => [lateCaptureLabel(row.cellProvenance?.clicks), row.visitsReason].filter(Boolean).join('. ')],
      ['Performance snapshot date', row => row.performanceSnapshotDate],
      ['Performance status', row => row.performanceStatus],
      ['Performance reason', row => [lateCaptureLabel(row.cellProvenance?.performance), row.performanceReason].filter(Boolean).join('. ')],
      ['Performance type', row => row.performanceType],
      ['Reviews fetched at', row => row.reviewFetchedAt],
      ['Cell provenance', row => JSON.stringify(row.cellProvenance || {})]
    ];
    for (const [label] of metadata) {
      const cell = document.createElement('th');
      cell.textContent = label;
      header.appendChild(cell);
    }
    exportTable.appendChild(header);
    const visibleRows = visiblePerformanceRows(currentRows, showEverything);
    let rowIndex = 0;
    for (const row of body.querySelectorAll('tr')) {
      const exportRow = document.createElement('tr');
      for (const sourceCell of row.cells) {
        const cell = document.createElement('td');
        cell.textContent = sourceCell.textContent;
        exportRow.appendChild(cell);
      }
      for (const [, value] of metadata) {
        const cell = document.createElement('td');
        cell.textContent = value(visibleRows[rowIndex]) ?? '';
        exportRow.appendChild(cell);
      }
      rowIndex++;
      exportTable.appendChild(exportRow);
    }
    const date = new Date().toISOString().slice(0, 10);
    const productCode = sanitizeFileNamePart(currentProduct.productCode);
    downloadCsvFromTable(exportTable,
      `product-performance-${currentVendor.vendorId}-${productCode}-${periodMode}-${date}.csv`);
  });
  retry.addEventListener('click', () => retryAction());
  vendorSelect.addEventListener('change', () => selectVendor(vendorSelect.value));
  productSelect.addEventListener('change', () => {
    currentProduct = currentVendor?.products.find(product => product.productCode === productSelect.value) || null;
    updateSelectionUrl();
    load();
  });
  document.querySelector('a[href="/private/product-performance"]')?.setAttribute('aria-current', 'page');
  return loadOptions();
}

if (typeof document !== 'undefined' && document.getElementById('productPerformancePage')) {
  initProductPerformance();
}
