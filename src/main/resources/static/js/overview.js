import {createThemedChart, observeChartTheme} from './chart-theme.js';
import {createInfoTooltip} from './info-tooltip.js';

const integerFormat = new Intl.NumberFormat('en-US', {maximumFractionDigits: 0});
const monthFormat = new Intl.DateTimeFormat('en-US', {month: 'long', year: 'numeric', timeZone: 'UTC'});
const shortMonthFormat = new Intl.DateTimeFormat('en-US', {month: 'short', timeZone: 'UTC'});
const shortDateFormat = new Intl.DateTimeFormat('en-US', {month: 'short', day: 'numeric', timeZone: 'UTC'});
const dateFormat = new Intl.DateTimeFormat('en-US', {month: 'short', day: 'numeric', year: 'numeric', timeZone: 'UTC'});
const dayMillis = 86_400_000;
const maxRangeDays = 366;
const companyPalette = ['#3b82f6', '#f97316', '#14b8a6', '#a855f7', '#ef4444', '#06b6d4', '#eab308', '#ec4899', '#6366f1', '#84cc16', '#d97706', '#64748b'];

function isDashboardMonth(month) {
  return typeof month === 'string' && /^(?!0000)\d{4}-(0[1-9]|1[0-2])$/.test(month);
}

export function overviewCalendar(month) {
  if (!isDashboardMonth(month)) throw new Error('Invalid dashboard month');
  const lastDay = new Date(`${month}-01T00:00:00Z`);
  lastDay.setUTCMonth(lastDay.getUTCMonth() + 1, 0);
  return Array.from({length: lastDay.getUTCDate()}, (_, index) => `${month}-${String(index + 1).padStart(2, '0')}`);
}

function dateMillis(value) {
  if (typeof value !== 'string' || !/^(?!0000)\d{4}-\d{2}-\d{2}$/.test(value)) return NaN;
  const date = new Date(`${value}T00:00:00Z`);
  return Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === value ? date.getTime() : NaN;
}

function rangeDayCount(fromDate, throughDate) {
  return (dateMillis(throughDate) - dateMillis(fromDate)) / dayMillis + 1;
}

function rangeCalendar(fromDate, throughDate) {
  const count = rangeDayCount(fromDate, throughDate);
  if (!Number.isInteger(count) || count < 1 || count > maxRangeDays) throw new Error('Invalid dashboard date range');
  const firstDay = dateMillis(fromDate);
  return Array.from({length: count}, (_, index) => new Date(firstDay + index * dayMillis).toISOString().slice(0, 10));
}

function periodName({month, fromDate, throughDate}) {
  if (month) return monthFormat.format(new Date(`${month}-01T00:00:00Z`));
  const end = dateFormat.format(dateMillis(throughDate));
  if (fromDate === throughDate) return end;
  const startFormat = fromDate.slice(0, 4) === throughDate.slice(0, 4) ? shortDateFormat : dateFormat;
  return `${startFormat.format(dateMillis(fromDate))} – ${end}`;
}

function validateReport(report) {
  const labels = report.month ? overviewCalendar(report.month) : rangeCalendar(report.fromDate, report.throughDate);
  const throughIndex = labels.indexOf(report.throughDate);
  if (throughIndex < 0 || !Array.isArray(report.days) || report.days.length !== throughIndex + 1
      || report.days.some((day, index) => day !== labels[index]) || !Array.isArray(report.companies)
      || !Number.isSafeInteger(report.unassignedReturns)) {
    throw new Error('Invalid dashboard report');
  }
  const keys = new Set();
  for (const company of report.companies) {
    if (typeof company.key !== 'string' || !company.key || keys.has(company.key)
        || typeof company.name !== 'string' || ['orders', 'returns'].some(key =>
      !Array.isArray(company[key]) || company[key].length !== report.days.length
      || company[key].some(quantity => !Number.isSafeInteger(quantity)))) {
      throw new Error('Invalid company quantities');
    }
    keys.add(company.key);
  }
  const products = report.products ?? [];
  if (!Array.isArray(products)) throw new Error('Invalid dashboard products');
  const pnks = new Set();
  for (const product of products) {
    if (typeof product.pnk !== 'string' || !product.pnk || pnks.has(product.pnk)
        || typeof product.name !== 'string' || !Array.isArray(product.companyKeys) || !Array.isArray(product.days)
        || product.companyKeys.some(key => !keys.has(key))) {
      throw new Error('Invalid dashboard product');
    }
    pnks.add(product.pnk);
    const companyKeys = new Set(product.companyKeys);
    const daysByCompany = new Map();
    for (const day of product.days) {
      if (!companyKeys.has(day.companyKey) || !Number.isInteger(day.day) || day.day < 1 || day.day > report.days.length
          || !Number.isSafeInteger(day.orders) || !Number.isSafeInteger(day.returns)) {
        throw new Error('Invalid dashboard product quantities');
      }
      const days = daysByCompany.get(day.companyKey) ?? new Set();
      if (days.has(day.day)) throw new Error('Duplicate dashboard product day');
      days.add(day.day);
      daysByCompany.set(day.companyKey, days);
    }
  }
  return labels;
}

export function initOverview({document = globalThis.document, fetch = globalThis.fetch,
  Chart = globalThis.Chart, getComputedStyle = globalThis.getComputedStyle, window = globalThis.window} = {}) {
  const byId = suffix => document.getElementById(`overview${suffix}`);
  const dashboard = byId('Dashboard');
  if (!dashboard) return null;
  const createChart = (canvas, config) => createThemedChart(Chart, canvas, config, {element: dashboard, getComputedStyle});
  const refreshButton = byId('Refresh');
  const monthButton = byId('MonthSelect');
  const monthPicker = byId('MonthPicker');
  const rangeButton = byId('RangeSelect');
  const rangePicker = byId('RangePicker');
  const rangeForm = byId('RangeForm');
  const rangeFrom = byId('RangeFrom');
  const rangeTo = byId('RangeTo');
  const rangeError = byId('RangeError');
  const monthControl = {button: monthButton, picker: monthPicker};
  const rangeControl = {button: rangeButton, picker: rangePicker};
  const pickerYearHeading = byId('PickerYear');
  const pickerMonths = byId('PickerMonths');
  const previousYearButton = byId('PreviousYear');
  const nextYearButton = byId('NextYear');
  const status = byId('Status');
  const companies = byId('Companies');
  let panels = [];
  let loading = false;
  let disposed = false;
  let currentMonth = null;
  let serverToday = null;
  let displayedReport = null;
  let requestedPeriod = null;
  let openPicker = null;
  let pickerYear;
  let localChartError = null;
  const companyColors = new Map();
  const filters = {orders: {companyKey: '', pnk: ''}, returns: {companyKey: '', pnk: ''}};

  function monthName(month) {
    return monthFormat.format(new Date(`${month}-01T00:00:00Z`));
  }

  function element(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function companyLabels(report) {
    const names = new Map();
    for (const company of report.companies) {
      const group = names.get(company.name) ?? [];
      group.push(company.key);
      names.set(company.name, group);
    }
    for (const keys of names.values()) keys.sort();
    return new Map(report.companies.map(company => {
      const group = names.get(company.name);
      return [company.key, group.length > 1 ? `${company.name} (${group.indexOf(company.key) + 1})` : company.name];
    }));
  }

  function productLabel(product) {
    return product.name === product.pnk || !product.name.trim() ? product.pnk : `${product.name} · ${product.pnk}`;
  }

  function productOptions(report, companyKey) {
    return (report.products ?? []).filter(product => !companyKey || product.companyKeys.includes(companyKey));
  }

  function series(report, labels, metric, companyKey, product, names) {
    const unitLabel = metric === 'orders' ? 'Ordered units' : 'Returned units';
    const isRange = Boolean(report.fromDate);
    const companyScope = companyKey ? names.get(companyKey) : 'All companies';
    const scope = product ? `${companyScope} · ${productLabel(product)}` : companyScope;
    const visible = report.companies.filter(company => (!companyKey || company.key === companyKey)
      && (!product || product.companyKeys.includes(company.key)));
    const quantities = product ? new Map(visible.map(company => [company.key, Array(report.days.length).fill(0)]))
      : new Map(visible.map(company => [company.key, company[metric]]));
    for (const day of product?.days ?? []) {
      const values = quantities.get(day.companyKey);
      if (values) values[day.day - 1] = day[metric];
    }
    const total = Array.from(quantities.values()).reduce((sum, values) => sum + values.reduce((a, b) => a + b, 0), 0);
    const styles = getComputedStyle?.(dashboard);
    const textColor = styles?.getPropertyValue('--muted').trim() || '#5f6f85';
    const gridColor = styles?.getPropertyValue('--border').trim() || '#dce3ee';
    return {scope, total, config: {
      type: 'line',
      data: {
        labels,
        datasets: visible.map(company => ({label: names.get(company.key),
          data: labels.map((_, day) => quantities.get(company.key)[day] ?? null),
          borderColor: companyColors.get(company.key), backgroundColor: companyColors.get(company.key), borderWidth: 2,
          fill: false, cubicInterpolationMode: 'monotone', tension: 0.3, spanGaps: false,
          pointRadius: 2, pointHoverRadius: 4, pointHitRadius: 8}))
      },
      options: {
        responsive: true, maintainAspectRatio: false, animation: false,
        interaction: {mode: 'index', intersect: false},
        scales: {
          x: {title: {display: true, text: isRange ? 'Date' : 'Day of month', color: textColor}, grid: {display: false},
            ticks: {color: textColor, maxRotation: 0, autoSkip: true, maxTicksLimit: 12,
              callback(value) {
                const day = this.getLabelForValue(value);
                return isRange ? shortDateFormat.format(dateMillis(day)) : String(Number(day.slice(-2)));
              }}},
          y: {beginAtZero: true, title: {display: true, text: unitLabel, color: textColor}, grid: {color: gridColor},
            ticks: {color: textColor, precision: 0, callback: value => Number.isInteger(value) ? integerFormat.format(value) : ''}}
        },
        plugins: {
          legend: {display: true, position: 'bottom', onClick() {},
            labels: {color: textColor, usePointStyle: true, boxWidth: 8, boxHeight: 8}},
          tooltip: {callbacks: {
            title: items => items[0]?.label ?? '',
            label: context => `${context.dataset.label}: ${integerFormat.format(context.parsed.y)} ${metric === 'orders' ? 'ordered' : 'returned'} unit${Math.abs(context.parsed.y) === 1 ? '' : 's'}`
          }}
        }
      }
    }};
  }

  function setSummary(panel, selection) {
    const {report} = panel;
    const period = report.fromDate ? 'period total' : report.month === (currentMonth ?? report.month) ? 'month to date' : 'monthly total';
    const span = report.fromDate ? `from ${report.fromDate} through ${report.throughDate}`
      : `in ${report.month}, through ${report.throughDate}`;
    const units = panel.metric === 'orders' ? 'ordered units' : 'returned units';
    panel.total.textContent = integerFormat.format(selection.total);
    panel.scope.textContent = `${selection.scope} · ${units} · ${period}`;
    panel.canvas.setAttribute('aria-label', `${selection.scope}: daily ${units} ${span}`);
  }

  function canvasFor(panel) {
    const canvas = element('canvas');
    canvas.id = `${panel.prefix}Chart`;
    canvas.setAttribute('role', 'img');
    canvas.setAttribute('aria-describedby', `${panel.prefix}Summary`);
    return canvas;
  }

  function chartInfo(metric, report, prefix, title) {
    const range = Boolean(report.fromDate);
    const current = range ? report.throughDate === serverToday : report.month === (currentMonth ?? report.month);
    const units = metric === 'orders' ? 'ordered units' : 'returned units';
    const definition = metric === 'orders'
      ? 'Orders show product units from finalized and returned orders by order date. Returned units are not deducted from Orders.'
      : 'Returns show product units from finalized return requests by request date, without subtracting them from Orders.';
    const start = range ? ` from ${report.fromDate}` : '';
    const timing = current ? 'Today is still in progress. ' : range ? '' : 'Full month. ';
    return createInfoTooltip({document, prefix, label: `About ${title}`,
      text: `Daily ${units}${start} through ${report.throughDate}. ${timing}${definition}`});
  }

  function filterField(prefix, name) {
    const field = element('div', 'overview-company-field');
    const label = element('label', '', name);
    const select = element('select');
    select.id = `${prefix}${name}`;
    label.setAttribute('for', select.id);
    field.appendChild(label);
    field.appendChild(select);
    return {field, select};
  }

  function option(value, label) {
    const node = element('option', '', label);
    node.value = value;
    return node;
  }

  function setFilterAvailability(panel) {
    panel.companySelect.disabled = loading || !panel.report.companies.length;
    panel.productSelect.disabled = loading || panel.productSelect.children.length < 2;
  }

  function setProductOptions(panel, options, pnk) {
    panel.productSelect.replaceChildren(option('', 'All products'),
      ...options.map(product => option(product.pnk, productLabel(product))));
    panel.productSelect.value = pnk;
  }

  function chartCard(metric, report, labels, names, companyKey, preferredPnk) {
    const title = metric === 'orders' ? 'Orders' : 'Returns';
    const prefix = `overview${title}`;
    const card = element('article', `overview-card overview-card--${metric}`);
    card.setAttribute('aria-labelledby', `${prefix}Title`);
    const header = element('div', 'overview-card-header');
    const headingWrap = element('div', 'overview-card-heading');
    const info = chartInfo(metric, report, prefix, title);
    const heading = element('h2', 'overview-card-title', title);
    heading.id = `${prefix}Title`;
    headingWrap.appendChild(info.wrap);
    headingWrap.appendChild(heading);
    header.appendChild(headingWrap);
    const controls = element('div', 'overview-chart-filters');
    const companyField = filterField(prefix, 'Company');
    const productField = filterField(prefix, 'Product');
    const companySelect = companyField.select;
    companySelect.replaceChildren(option('', 'All companies'),
      ...report.companies.map(company => option(company.key, names.get(company.key))));
    companySelect.value = companyKey;
    controls.appendChild(companyField.field);
    controls.appendChild(productField.field);
    header.appendChild(controls);
    card.appendChild(header);
    const summary = element('p', 'overview-total');
    summary.id = `${prefix}Summary`;
    const total = element('strong');
    total.id = `${prefix}Total`;
    const scope = element('span');
    scope.id = `${prefix}Scope`;
    summary.appendChild(total);
    summary.appendChild(scope);
    card.appendChild(summary);
    const wrap = element('div', 'overview-chart');
    card.appendChild(wrap);
    const options = productOptions(report, companyKey);
    const product = options.find(candidate => candidate.pnk === preferredPnk);
    const selection = {companyKey, pnk: product?.pnk ?? ''};
    const panel = {card, prefix, companySelect, productSelect: productField.select, total, scope, wrap, metric, report,
      labels, names, filters: selection, info};
    setProductOptions(panel, options, selection.pnk);
    setFilterAvailability(panel);
    panel.canvas = canvasFor(panel);
    wrap.appendChild(panel.canvas);
    const chart = series(report, labels, metric, companyKey, product, names);
    setSummary(panel, chart);
    panel.config = chart.config;
    panel.onChange = () => filterPanel(panel);
    companySelect.addEventListener('change', panel.onChange);
    panel.productSelect.addEventListener('change', panel.onChange);
    return panel;
  }

  function filterPanel(panel) {
    if (loading || disposed) return;
    const companyKey = panel.names.has(panel.companySelect.value) ? panel.companySelect.value : '';
    const options = productOptions(panel.report, companyKey);
    const product = options.find(candidate => candidate.pnk === panel.productSelect.value);
    const pnk = product?.pnk ?? '';
    const selection = series(panel.report, panel.labels, panel.metric, companyKey, product, panel.names);
    const oldCanvas = panel.canvas;
    const canvas = canvasFor(panel);
    panel.wrap.replaceChildren(canvas);
    try {
      const replacement = createChart(canvas, selection.config);
      panel.chart.destroy();
      panel.chart = replacement;
      panel.canvas = canvas;
      if (companyKey !== panel.filters.companyKey) setProductOptions(panel, options, pnk);
      panel.companySelect.value = companyKey;
      panel.productSelect.value = pnk;
      panel.filters = {companyKey, pnk};
      filters[panel.metric] = panel.filters;
      setFilterAvailability(panel);
      setSummary(panel, selection);
      if (localChartError?.metric === panel.metric) {
        status.dataset.state = localChartError.previousState;
        status.textContent = localChartError.previousText;
        localChartError = null;
      }
    } catch {
      panel.wrap.replaceChildren(oldCanvas);
      panel.companySelect.value = panel.filters.companyKey;
      panel.productSelect.value = panel.filters.pnk;
      localChartError ??= {previousState: status.dataset.state, previousText: status.textContent};
      localChartError.metric = panel.metric;
      status.dataset.state = 'error';
      status.textContent = 'Unable to update the chart. Select a company or product to retry.';
    }
  }

  function destroyPanel(panel) {
    panel.info.destroy();
    panel.companySelect.removeEventListener('change', panel.onChange);
    panel.productSelect.removeEventListener('change', panel.onChange);
    panel.chart?.destroy();
  }

  function render(report) {
    const labels = validateReport(report);
    if (currentMonth && report.month && report.month < currentMonth && report.days.length !== labels.length) {
      throw new Error('Historical dashboard report must cover the full month');
    }
    for (const company of [...report.companies].sort((a, b) => a.key.localeCompare(b.key))) {
      if (!companyColors.has(company.key)) {
        const index = companyColors.size;
        companyColors.set(company.key, companyPalette[index] ?? `hsl(${(index * 137.508 + 220) % 360} 65% 50%)`);
      }
    }
    const names = companyLabels(report);
    const replacements = ['orders', 'returns'].map(metric => {
      const {companyKey, pnk} = filters[metric];
      return chartCard(metric, report, labels, names, names.has(companyKey) ? companyKey : '', pnk);
    });
    // Build the replacement before discarding the last successful report.
    const oldChildren = Array.from(companies.children);
    companies.replaceChildren(...replacements.map(panel => panel.card));
    try {
      for (const panel of replacements) panel.chart = createChart(panel.canvas, panel.config);
    } catch (error) {
      replacements.forEach(destroyPanel);
      companies.replaceChildren(...oldChildren);
      throw error;
    }
    panels.forEach(destroyPanel);
    panels = replacements;
    for (const panel of panels) filters[panel.metric] = panel.filters;
    byId('Month').textContent = periodName(report);
    byId('Empty').hidden = report.companies.length > 0;
    const notice = byId('Unassigned');
    notice.hidden = report.unassignedReturns === 0;
    const singular = Math.abs(report.unassignedReturns) === 1;
    notice.textContent = report.unassignedReturns !== 0
      ? `${integerFormat.format(report.unassignedReturns)} returned unit${singular ? '' : 's'} could not be assigned to a company and ${singular ? 'is' : 'are'} excluded from these charts.`
      : '';
    displayedReport = report;
    if (report.month) {
      currentMonth ??= report.month;
      if (report.month === currentMonth) serverToday = report.throughDate;
      requestedPeriod = {month: report.month};
    }
  }

  function renderPickerYear() {
    const year = String(pickerYear).padStart(4, '0');
    pickerYearHeading.textContent = year;
    previousYearButton.disabled = pickerYear === 1;
    nextYearButton.disabled = pickerYear === Number(currentMonth.slice(0, 4));
    const buttons = Array.from({length: 12}, (_, index) => {
      const month = `${year}-${String(index + 1).padStart(2, '0')}`;
      const label = shortMonthFormat.format(new Date(`${month}-01T00:00:00Z`));
      const button = element('button', '', label);
      button.type = 'button';
      button.dataset.month = month;
      button.disabled = month > currentMonth;
      button.setAttribute('aria-label', monthName(month));
      button.setAttribute('aria-pressed', String(month === requestedPeriod.month));
      return button;
    });
    pickerMonths.replaceChildren(...buttons);
    const anchorMonth = requestedPeriod.month ?? requestedPeriod.throughDate.slice(0, 7);
    return buttons.find(button => button.dataset.month === anchorMonth) ?? buttons[0];
  }

  function closePeriodPicker(restoreFocus = false) {
    if (!openPicker) return;
    const {button, picker} = openPicker;
    openPicker = null;
    picker.hidden = true;
    button.setAttribute('aria-expanded', 'false');
    document.removeEventListener('pointerdown', dismissOutsidePicker);
    document.removeEventListener('focusin', dismissOutsidePicker);
    document.removeEventListener('keydown', dismissPickerOnEscape);
    if (restoreFocus) button.focus();
  }

  function showPeriodPicker(control, focus) {
    closePeriodPicker();
    openPicker = control;
    control.picker.hidden = false;
    control.button.setAttribute('aria-expanded', 'true');
    document.addEventListener('pointerdown', dismissOutsidePicker);
    document.addEventListener('focusin', dismissOutsidePicker);
    document.addEventListener('keydown', dismissPickerOnEscape);
    focus.focus();
  }

  function dismissOutsidePicker(event) {
    if (openPicker && !openPicker.button.contains(event.target) && !openPicker.picker.contains(event.target)) closePeriodPicker();
  }

  function dismissPickerOnEscape(event) {
    if (event.key !== 'Escape') return;
    event.preventDefault();
    closePeriodPicker(true);
  }

  function toggleMonthPicker() {
    if (loading || disposed || !requestedPeriod) return;
    if (openPicker === monthControl) {
      closePeriodPicker(true);
      return;
    }
    pickerYear = Number((requestedPeriod.month ?? requestedPeriod.throughDate).slice(0, 4));
    showPeriodPicker(monthControl, renderPickerYear());
  }

  function movePickerYear(direction, button) {
    if (monthPicker.hidden || button.disabled) return;
    pickerYear += direction;
    const month = renderPickerYear();
    if (button.disabled) month.focus();
  }

  function showPreviousYear() { movePickerYear(-1, previousYearButton); }
  function showNextYear() { movePickerYear(1, nextYearButton); }

  function chooseMonth(event) {
    const button = event.target;
    const month = button.dataset.month;
    if (loading || monthPicker.hidden || !pickerMonths.contains(button) || !isDashboardMonth(month)
        || button.disabled || month > currentMonth) return;
    requestedPeriod = {month};
    closePeriodPicker(true);
    return refresh();
  }

  function clearRangeError() {
    rangeError.textContent = '';
  }

  function toggleRangePicker() {
    if (loading || disposed || !displayedReport) return;
    if (openPicker === rangeControl) {
      closePeriodPicker(true);
      return;
    }
    rangeFrom.max = rangeTo.max = serverToday;
    rangeFrom.value = requestedPeriod.fromDate ?? displayedReport.days[0];
    rangeTo.value = requestedPeriod.throughDate ?? displayedReport.throughDate;
    clearRangeError();
    showPeriodPicker(rangeControl, rangeFrom);
  }

  function applyDateRange(event) {
    event.preventDefault();
    if (loading || disposed || openPicker !== rangeControl) return;
    const fromDate = rangeFrom.value;
    const throughDate = rangeTo.value;
    const count = rangeDayCount(fromDate, throughDate);
    if (!Number.isInteger(count) || count < 1 || count > maxRangeDays || throughDate > serverToday) {
      rangeError.textContent = 'Choose a start and end date within 366 days, ending no later than today.';
      return;
    }
    requestedPeriod = {fromDate, throughDate};
    closePeriodPicker(true);
    return refresh();
  }

  async function refresh() {
    if (loading || disposed) return;
    const period = requestedPeriod;
    closePeriodPicker();
    localChartError = null;
    loading = true;
    refreshButton.disabled = true;
    monthButton.setAttribute('aria-disabled', 'true');
    rangeButton.setAttribute('aria-disabled', 'true');
    panels.forEach(setFilterAvailability);
    dashboard.setAttribute('aria-busy', 'true');
    status.dataset.state = 'loading';
    status.textContent = displayedReport ? 'Refreshing dashboard…' : 'Loading dashboard…';
    try {
      const query = new URLSearchParams();
      if (period?.month) query.set('month', period.month);
      if (period?.fromDate) {
        query.set('from', period.fromDate);
        query.set('to', period.throughDate);
      }
      const response = await fetch(`/app/overview${query.size ? `?${query}` : ''}`,
        {headers: {Accept: 'application/json'}, cache: 'no-store'});
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      const report = await response.json();
      if (disposed) return;
      if (period?.fromDate) {
        if (report.month || report.fromDate !== period.fromDate || report.throughDate !== period.throughDate) {
          throw new Error('Dashboard date range does not match selection');
        }
      } else if (report.fromDate || !isDashboardMonth(report.month) || period && report.month !== period.month) {
        throw new Error('Dashboard month does not match selection');
      }
      render(report);
      status.dataset.state = 'ready';
      status.textContent = '';
    } catch {
      if (disposed) return;
      status.dataset.state = 'error';
      status.textContent = displayedReport
        ? `Unable to load ${periodName(period)}. Displayed figures are for ${periodName(displayedReport)} from the previous successful load. Select Refresh to retry.`
        : 'Unable to load the dashboard. Select Refresh to retry.';
    } finally {
      loading = false;
      if (!disposed) {
        refreshButton.disabled = false;
        for (const button of [monthButton, rangeButton]) {
          button.disabled = !displayedReport;
          button.setAttribute('aria-disabled', String(button.disabled));
        }
        panels.forEach(setFilterAvailability);
        dashboard.setAttribute('aria-busy', 'false');
      }
    }
  }

  refreshButton.addEventListener('click', refresh);
  monthButton.addEventListener('click', toggleMonthPicker);
  rangeButton.addEventListener('click', toggleRangePicker);
  rangeForm.addEventListener('input', clearRangeError);
  rangeForm.addEventListener('submit', applyDateRange);
  previousYearButton.addEventListener('click', showPreviousYear);
  nextYearButton.addEventListener('click', showNextYear);
  pickerMonths.addEventListener('click', chooseMonth);
  const stopThemeObserver = observeChartTheme(() => panels.map(panel => panel.chart),
    {window, element: dashboard, getComputedStyle});
  const ready = refresh();
  return {ready, refresh, destroy() {
    disposed = true;
    closePeriodPicker();
    stopThemeObserver();
    refreshButton.removeEventListener('click', refresh);
    monthButton.removeEventListener('click', toggleMonthPicker);
    rangeButton.removeEventListener('click', toggleRangePicker);
    rangeForm.removeEventListener('input', clearRangeError);
    rangeForm.removeEventListener('submit', applyDateRange);
    previousYearButton.removeEventListener('click', showPreviousYear);
    nextYearButton.removeEventListener('click', showNextYear);
    pickerMonths.removeEventListener('click', chooseMonth);
    panels.forEach(destroyPanel);
    panels = [];
  }};
}

if (typeof document !== 'undefined') initOverview();
