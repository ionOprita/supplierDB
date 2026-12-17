import {createThemedChart, observeChartTheme} from './chart-theme.js';

const hourMillis = 3_600_000;
const numberFormat = new Intl.NumberFormat('en-US', {maximumFractionDigits: 2});
const percentFormat = new Intl.NumberFormat('en-US', {style: 'percent', maximumFractionDigits: 2});
const timestampFormat = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Europe/Bucharest', year: 'numeric', month: 'short', day: 'numeric',
  hour: '2-digit', minute: '2-digit', second: '2-digit', timeZoneName: 'shortOffset'
});
const tickFormat = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Europe/Bucharest', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit'
});
const byteUnits = ['B', 'KiB', 'MiB', 'GiB', 'TiB', 'PiB', 'EiB'];
const colors = ['#2563eb', '#ea580c', '#0d9488', '#9333ea', '#e11d48'];

function formatBytes(bytes) {
  let unit = 0;
  while (bytes >= 1024 && unit < byteUnits.length - 1) {
    bytes /= 1024;
    unit++;
  }
  return `${numberFormat.format(bytes)} ${byteUnits[unit]}`;
}

const charts = [
  {canvas: 'usageLoad', format: value => numberFormat.format(value), metrics: [
    {key: 'load1', label: 'One-minute load average'}
  ]},
  {canvas: 'usageRatios', format: value => percentFormat.format(value), max: 1, metrics: [
    {key: 'ramUsedRatio', label: 'RAM used'},
    {key: 'diskUsedRatio', label: 'Root disk used'}
  ]},
  {canvas: 'usageProcessRam', format: formatBytes, metrics: [
    {key: 'javaRamBytes', label: 'Java RAM'},
    {key: 'postgresRamBytes', label: 'PostgreSQL RAM'}
  ]},
  {canvas: 'usageDirectories', format: formatBytes, metrics: [
    {key: 'adsJsonBytes', label: '/var/lib/supplierdb/AdsJSON', series: 'AdsJSON'},
    {key: 'releasesBytes', label: '/var/lib/supplierdb/releases', series: 'releases'},
    {key: 'tmpBytes', label: '/var/lib/supplierdb/tmp', series: 'tmp'},
    {key: 'supplierdbBytes', label: '/var/lib/supplierdb'},
    {key: 'postgresDirectoryBytes', label: '/var/lib/postgresql'}
  ]}
];

function timeline(samples) {
  const points = [];
  let previousHour = null;
  for (const sample of samples) {
    const x = Date.parse(sample.sampledAt);
    const hour = Math.floor(x / hourMillis);
    if (previousHour !== null && hour > previousHour + 1) {
      points.push({x: (previousHour + 1) * hourMillis, sample: null});
    }
    points.push({x, sample});
    previousHour = hour;
  }
  return points;
}

function chartConfig({format, max, metrics}, points, from, to) {
  return {
    type: 'line',
    data: {
      datasets: metrics.map(({key, label, series}, index) => ({
        label: series ?? label,
        data: points.map(({x, sample}) => ({x, y: sample?.[key] ?? null})),
        borderColor: colors[index],
        backgroundColor: colors[index],
        borderWidth: 2,
        pointRadius: 1.5,
        pointHoverRadius: 4,
        spanGaps: false
      }))
    },
    options: {
      animation: false,
      maintainAspectRatio: false,
      parsing: false,
      interaction: {mode: 'index', intersect: false},
      scales: {
        x: {type: 'linear', min: from, max: to, ticks: {maxTicksLimit: 7, callback: value => tickFormat.format(value)}},
        y: {min: 0, max, ticks: {callback: format}}
      },
      plugins: {
        legend: metrics.length > 1 ? {position: 'bottom'} : false,
        tooltip: {
          callbacks: {
            title: items => timestampFormat.format(items[0].parsed.x),
            label: item => `${item.dataset.label}: ${format(item.parsed.y)}`
          }
        }
      }
    }
  };
}

const dashboard = document.getElementById('usageDashboard');
const latest = document.getElementById('usageLatest');
const status = document.getElementById('usageStatus');
const range = document.getElementById('usageRange');
const chartContainer = document.getElementById('usageCharts');
const activeCharts = [];
let latestLoaded = false;

function renderLatest(readings) {
  const rows = charts.flatMap(({format, metrics}) => metrics.map(({key, label}) => {
    const row = document.createElement('tr');
    const heading = document.createElement('th');
    heading.scope = 'row';
    heading.textContent = label;
    row.append(heading);

    const value = row.insertCell();
    const recorded = row.insertCell();
    const reading = readings[key];
    value.textContent = reading ? format(reading.value) : 'Unavailable';
    if (reading) {
      const time = document.createElement('time');
      time.dateTime = reading.sampledAt;
      time.textContent = timestampFormat.format(new Date(reading.sampledAt));
      recorded.append(time);
    } else {
      recorded.textContent = '—';
    }
    return row;
  }));
  latest.replaceChildren(...rows);
  latestLoaded = true;
}

function renderHistory(report) {
  for (const chart of activeCharts.splice(0)) chart.destroy();
  const samples = report.samples;
  chartContainer.hidden = samples.length === 0;
  if (chartContainer.hidden) {
    status.dataset.state = 'empty';
    status.textContent = Object.keys(report.latest).length
      ? 'No usage samples in this range.'
      : 'No usage samples yet. Usage is collected hourly on Linux.';
    return;
  }
  const points = timeline(samples);
  const from = Date.parse(report.from);
  const to = Date.parse(report.to);
  for (const definition of charts) {
    activeCharts.push(createThemedChart(Chart, document.getElementById(definition.canvas),
      chartConfig(definition, points, from, to), {element: dashboard}));
  }
  status.dataset.state = 'ready';
  status.textContent = 'Chart times are shown in Europe/Bucharest.';
}

async function loadUsage() {
  range.disabled = true;
  status.dataset.state = 'loading';
  status.textContent = 'Loading history…';
  chartContainer.hidden = true;
  try {
    const response = await fetch(`/admin/usage/history?range=${encodeURIComponent(range.value)}`, {
      headers: {Accept: 'application/json'},
      cache: 'no-store'
    });
    if (!response.ok) throw new Error(`Usage history request failed (${response.status})`);
    const report = await response.json();
    renderLatest(report.latest);
    renderHistory(report);
  } catch {
    chartContainer.hidden = true;
    status.dataset.state = 'error';
    status.textContent = 'Could not load usage history.';
    if (!latestLoaded) latest.rows[0].cells[0].textContent = 'Could not load latest values.';
  } finally {
    range.disabled = false;
  }
}

observeChartTheme(() => activeCharts, {element: dashboard});
range.addEventListener('change', loadUsage);
loadUsage();
