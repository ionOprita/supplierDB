// Run with: node --test src/test/js/tasks-filtering.test.mjs
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { setImmediate } from 'node:timers/promises';
import test from 'node:test';

const moduleUrl = source => `data:text/javascript;base64,${Buffer.from(source).toString('base64')}`;
const common = moduleUrl(await readFile(new URL('../../main/resources/static/js/common.js', import.meta.url), 'utf8'));
const source = await readFile(new URL('../../main/resources/static/js/table-common.js', import.meta.url), 'utf8');
const { initTaskTable } = await import(moduleUrl(source.replace('"./common.js"', JSON.stringify(common))));

class Element {
  constructor(tag) {
    this.tag = tag;
    this.children = [];
    this.attributes = new Map();
    this.listeners = new Map();
    this.dataset = {};
    this.value = '';
    this.classes = new Set();
    this.classList = {
      add: (...classes) => classes.forEach(value => this.classes.add(value)),
      toggle: (value, enabled) => enabled ? this.classes.add(value) : this.classes.delete(value)
    };
  }
  get rows() { return this.children; }
  get cells() { return this.children; }
  set textContent(value) { this.children = []; this.text = String(value); }
  get textContent() { return (this.text ?? '') + this.children.map(child => child.textContent).join(''); }
  set innerHTML(value) { this.children = []; this.text = ''; this.html = String(value); }
  get innerHTML() { return this.html ?? ''; }
  appendChild(child) {
    if (child.tag === 'fragment') this.children.push(...child.children);
    else this.children.push(child);
    return child;
  }
  replaceChildren(...children) { this.children = children; this.text = ''; }
  setAttribute(name, value) { this.attributes.set(name, value); }
  removeAttribute(name) { this.attributes.delete(name); }
  addEventListener(name, listener) { this.listeners.set(name, listener); }
  fire(name) { return this.listeners.get(name)?.({ target: this }); }
  querySelectorAll(selector) {
    const className = selector.startsWith('.') ? selector.slice(1) : null;
    return this.children.flatMap(child => [
      ...(className != null && child.classes.has(className) ? [child] : []),
      ...child.querySelectorAll(selector)
    ]);
  }
}

const started = [2026, 10, 14, 10, 0, 0];
const terminated = [2026, 10, 14, 10, 5, 0];
const failedTask = name => ({ name, started, terminated, error: 'Previous failure' });
const lane = (name, taskNames, activeTaskName = null) => ({ lane: name, taskNames, activeTaskName });
const pausesFor = (...names) => Object.fromEntries(names.map(name => [name, '2026-11-26T13:00:00Z']));
const jsonResponse = payload => ({ ok: true, status: 200, json: async () => payload });

async function withTable(initialState, callback) {
  const original = {
    document: globalThis.document,
    window: globalThis.window,
    fetch: globalThis.fetch
  };
  const elements = {
    tasksHead: new Element('thead'),
    tasksBody: new Element('tbody'),
    tasksTable: new Element('table'),
    refreshBtn: new Element('button'),
    pauseAllBtn: new Element('button'),
    resumeAllBtn: new Element('button'),
    taskNameFilter: new Element('input'),
    taskStatusFilter: new Element('select'),
    taskLaneFilter: new Element('select'),
    taskActionStatus: new Element('p'),
    taskSchedulerStatus: new Element('p')
  };
  const state = { rows: [], paused: {}, lanes: [], ...initialState };
  const requests = [];
  let autoRefresh;
  globalThis.document = {
    getElementById: id => elements[id] ?? null,
    createElement: tag => new Element(tag),
    createDocumentFragment: () => new Element('fragment')
  };
  globalThis.window = {
    addEventListener() {},
    setInterval(callback) { autoRefresh = callback; }
  };
  globalThis.fetch = async (url, options = {}) => {
    requests.push({ url, method: options.method ?? 'GET' });
    if (options.method === 'POST') {
      assert.equal(typeof state.onPost, 'function', 'Unexpected task action');
      return state.onPost(url);
    }
    if (url === '/app/tasks') {
      return state.failTasks ? { ok: false, status: 503 } : jsonResponse(state.rows);
    }
    if (url === '/app/tasks/paused?includeExpiry=true') return jsonResponse(state.paused);
    if (url === '/app/tasks/active') {
      return jsonResponse({
        lanes: state.lanes,
        stoppableTaskNames: state.stoppableTaskNames,
        stoppingTaskNames: state.stoppingTaskNames
      });
    }
    throw new Error(`Unexpected URL: ${url}`);
  };

  const names = () => elements.tasksBody.rows.map(row => row.cells[1].textContent);
  const setFilter = (elementId, value) => {
    const element = elements[elementId];
    element.value = value;
    element.fire(element.tag === 'input' ? 'input' : 'change');
  };
  const buttonFor = (taskName, buttonClass) => {
    const row = elements.tasksBody.rows.find(candidate => candidate.cells[1].textContent === taskName);
    assert.ok(row, `Missing task row: ${taskName}`);
    return row.querySelectorAll(`.${buttonClass}`)[0];
  };

  try {
    initTaskTable({
      tableId: 'tasksTable', theadId: 'tasksHead', tbodyId: 'tasksBody',
      dataUrl: '/app/tasks', pausedDataUrl: '/app/tasks/paused?includeExpiry=true', activeDataUrl: '/app/tasks/active',
      actionStatusId: 'taskActionStatus', schedulerStatusId: 'taskSchedulerStatus',
      nameFilterInputId: 'taskNameFilter',
      statusFilterSelectId: 'taskStatusFilter', laneFilterSelectId: 'taskLaneFilter',
      canRunTasks: state.canRunTasks ?? true,
      pauseAllButtonId: 'pauseAllBtn', pauseAllUrl: '/admin/tasks/pause-all',
      resumeAllButtonId: 'resumeAllBtn', resumeAllUrl: '/admin/tasks/resume-all',
      runUrlBuilder: taskName => `/admin/tasks/${encodeURIComponent(taskName)}/run`,
      pauseUrlBuilder: taskName => `/admin/tasks/${encodeURIComponent(taskName)}/pause`,
      resumeUrlBuilder: taskName => `/admin/tasks/${encodeURIComponent(taskName)}/resume`,
      stopUrlBuilder: taskName => `/admin/tasks/${encodeURIComponent(taskName)}/stop`,
      refreshIntervalMs: 10_000
    });
    await setImmediate();
    await callback({
      elements, state, requests, names, setFilter, buttonFor,
      refresh: () => elements.refreshBtn.fire('click'),
      autoRefresh: () => autoRefresh()
    });
  } finally {
    Object.assign(globalThis, original);
  }
}

test('combines local name, status, and lane filters and clears only the name', async () => {
  const importTrackingTask = 'Refresh import shipment tracking';
  const localTask = 'Delete cached files for alpha';
  const rows = [
    failedTask('Fetch reviews'),
    { name: 'REfetch Orders', started },
    failedTask('Fetch ads alpha'),
    failedTask('Fetch ads beta'),
    failedTask('Fetch Google data'),
    failedTask('Historical task'),
    failedTask('Fetch public reviews'),
    { name: importTrackingTask, started },
    { name: localTask, started }
  ];
  await withTable({
    rows,
    paused: pausesFor('Fetch ads beta'),
    lanes: [
      lane('emagApiLane', ['Fetch reviews', 'REfetch Orders']),
      lane('emagDashboardLane:alpha', ['Fetch ads alpha']),
      lane('emagDashboardLane:beta', ['Fetch ads beta']),
      lane('googleApiLane', ['Fetch Google data']),
      lane('emagReviewsLane', ['Fetch public reviews']),
      lane('importTrackingLane', [importTrackingTask], importTrackingTask),
      lane('localLane', [localTask], localTask)
    ],
    stoppableTaskNames: [importTrackingTask, localTask]
  }, async ({ elements, requests, names, setFilter, buttonFor }) => {
    assert.deepEqual(names(), rows.map(row => row.name));
    const loadedRequestCount = requests.length;

    setFilter('taskNameFilter', 'fE');
    assert.deepEqual(names(), rows.filter(row => row.name.toLowerCase().includes('fe')).map(row => row.name));
    setFilter('taskStatusFilter', 'ERROR');
    setFilter('taskLaneFilter', 'emagApiLane');
    assert.deepEqual(names(), ['Fetch reviews']);

    setFilter('taskNameFilter', 'CH ReV');
    assert.deepEqual(names(), ['Fetch reviews'], 'Matches a substring in the middle of the name');
    setFilter('taskNameFilter', 'no matching name');
    assert.deepEqual(names(), []);
    setFilter('taskNameFilter', '');
    assert.equal(elements.taskNameFilter.value, '');
    assert.equal(elements.taskStatusFilter.value, 'ERROR');
    assert.equal(elements.taskLaneFilter.value, 'emagApiLane');
    assert.deepEqual(names(), ['Fetch reviews']);

    setFilter('taskStatusFilter', '');
    setFilter('taskLaneFilter', 'emagDashboardLane');
    assert.deepEqual(names(), ['Fetch ads alpha', 'Fetch ads beta']);
    setFilter('taskStatusFilter', 'PAUSED');
    assert.deepEqual(names(), ['Fetch ads beta']);
    setFilter('taskStatusFilter', '');
    setFilter('taskLaneFilter', 'googleApiLane');
    assert.deepEqual(names(), ['Fetch Google data']);
    setFilter('taskLaneFilter', 'emagReviewsLane');
    assert.deepEqual(names(), ['Fetch public reviews']);
    for (const [laneName, taskName] of [['importTrackingLane', importTrackingTask], ['localLane', localTask]]) {
      setFilter('taskLaneFilter', laneName);
      assert.deepEqual(names(), [taskName]);
      const stopButton = buttonFor(taskName, 'task-stop-button');
      assert.equal(stopButton.attributes.get('aria-label'), 'Stop');
      assert.equal(stopButton.classes.has('task-action-icon'), true);
      assert.equal(stopButton.disabled, false);
    }
    setFilter('taskLaneFilter', '');
    assert.deepEqual(names(), rows.map(row => row.name), 'All includes tasks without configured lane metadata');
    assert.equal(requests.length, loadedRequestCount, 'Changing or clearing filters sends no requests');
  });
});

test('status filters follow displayed precedence for running, starting, paused, and error', async () => {
  await withTable({
    rows: [
      { name: 'Running with prior error', started, error: 'Previous failure' },
      failedTask('Starting with prior error'),
      failedTask('Paused with prior error'),
      failedTask('Failed'),
      { name: 'Successful', started, terminated, error: '   ' },
      { name: 'Never run' }
    ],
    paused: pausesFor('Running with prior error', 'Starting with prior error', 'Paused with prior error'),
    lanes: [lane('emagApiLane', ['Starting with prior error'], 'Starting with prior error')]
  }, async ({ elements, names, setFilter }) => {
    setFilter('taskStatusFilter', 'RUNNING');
    assert.deepEqual(names(), ['Running with prior error']);
    assert.match(elements.tasksBody.rows[0].cells[2].textContent, /^RUNNING /);
    assert.match(elements.tasksBody.rows[0].cells[2].textContent, /Paused until 26 Nov, 15:00 Bucharest/);
    setFilter('taskStatusFilter', 'PAUSED');
    assert.deepEqual(names(), ['Paused with prior error']);
    setFilter('taskStatusFilter', 'ERROR');
    assert.deepEqual(names(), ['Failed']);
    setFilter('taskStatusFilter', '');
    assert.equal(names().length, 6);
    assert.match(elements.tasksBody.rows[1].cells[2].textContent, /^STARTING /);
  });
});

test('retains filters and sorting across manual reload and automatic refresh', async () => {
  const taskNames = ['Task 2', 'Task 10', 'Task 1'];
  await withTable({
    rows: taskNames.map(failedTask),
    lanes: [lane('emagApiLane', ['Task 2', 'Task 10', 'Task 3', 'Task 4']), lane('googleApiLane', ['Task 1'])]
  }, async ({ elements, state, names, setFilter, refresh, autoRefresh }) => {
    const sortName = elements.tasksHead.rows[0].cells[1].children[0];
    sortName.fire('click');
    sortName.fire('click');
    setFilter('taskNameFilter', 'tAsK');
    setFilter('taskStatusFilter', 'ERROR');
    setFilter('taskLaneFilter', 'emagApiLane');
    assert.deepEqual(names(), ['Task 10', 'Task 2']);

    state.rows = [failedTask('Task 3'), { name: 'Task 2', started }, failedTask('Task 10'), failedTask('Task 1')];
    await refresh();
    assert.deepEqual(names(), ['Task 10', 'Task 3']);
    state.rows = [failedTask('Task 4'), failedTask('Task 10'), failedTask('Task 1')];
    await autoRefresh();
    assert.deepEqual(names(), ['Task 10', 'Task 4']);
    assert.equal(elements.tasksHead.rows[0].cells[1].attributes.get('aria-sort'), 'descending');
    assert.equal(elements.taskNameFilter.value, 'tAsK');
    assert.equal(elements.taskStatusFilter.value, 'ERROR');
    assert.equal(elements.taskLaneFilter.value, 'emagApiLane');

    setFilter('taskNameFilter', 'no match');
    sortName.fire('click');
    assert.deepEqual(names(), []);
    setFilter('taskNameFilter', '');
    assert.deepEqual(names(), ['Task 4', 'Task 10']);
  });
});

test('a filtered-out database-running task still blocks sibling tasks in its lane', async () => {
  await withTable({
    rows: [{ name: 'Hidden running task', started }, failedTask('Visible sibling')],
    lanes: [lane('emagApiLane', ['Hidden running task', 'Visible sibling'])]
  }, async ({ state, names, setFilter, buttonFor, autoRefresh }) => {
    setFilter('taskNameFilter', 'visible');
    assert.deepEqual(names(), ['Visible sibling']);
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, true);
    setFilter('taskStatusFilter', 'ERROR');
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, true);

    state.rows[0] = { name: 'Hidden running task', started, terminated };
    await autoRefresh();
    assert.deepEqual(names(), ['Visible sibling']);
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, false);
  });
});

test('pending and tracked runs retain lane blocking and completion feedback while hidden', async () => {
  let acceptRun;
  const acceptance = new Promise(resolve => { acceptRun = resolve; });
  await withTable({
    rows: [failedTask('Manual task'), failedTask('Visible sibling')],
    paused: pausesFor('Manual task'),
    lanes: [lane('emagApiLane', ['Manual task', 'Visible sibling'])],
    onPost: async () => acceptance
  }, async ({ elements, state, names, setFilter, buttonFor, autoRefresh }) => {
    const runningRequest = buttonFor('Manual task', 'task-run-button').fire('click');
    setFilter('taskStatusFilter', 'PAUSED');
    assert.deepEqual(names(), [], 'A pending manual run takes precedence over Paused');
    setFilter('taskStatusFilter', 'ERROR');
    assert.deepEqual(names(), ['Visible sibling']);
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, true);

    acceptRun({
      ok: true, status: 202, redirected: false,
      text: async () => JSON.stringify({ code: 'ACCEPTED', message: 'Manual task accepted.' })
    });
    await runningRequest;
    assert.deepEqual(names(), ['Visible sibling'], 'Checking a run result takes precedence over its prior error');
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, true);
    setFilter('taskStatusFilter', '');
    assert.match(elements.tasksBody.rows[0].cells[2].textContent, /^CHECKING RESULT · Paused until /);
    setFilter('taskNameFilter', 'visible');
    state.rows[0] = {
      name: 'Manual task', started: [2026, 10, 14, 11, 0, 0],
      terminated: [2026, 10, 14, 11, 5, 0], error: 'New failure'
    };
    await autoRefresh();
    assert.deepEqual(names(), ['Visible sibling']);
    assert.match(elements.taskActionStatus.textContent, /Manual task.*failed/);
    assert.equal(buttonFor('Visible sibling', 'task-run-button').disabled, false);
  });
});

test('stoppable tasks get icon controls and only the active run can be stopped', async () => {
  const taskName = 'Fetch new orders from eMAG and update GMV in DB';
  const siblingTaskName = 'Fetch RMAs from eMAG and update GMV in DB';
  const otherLaneTaskName = 'Fetch Google data';
  const taskNames = [taskName, siblingTaskName];
  const lanes = activeTaskName => [
    lane('emagApiLane', taskNames, activeTaskName),
    lane('googleApiLane', [otherLaneTaskName])
  ];
  await withTable({
    rows: [...taskNames, otherLaneTaskName].map(name => ({ name })),
    lanes: lanes(),
    stoppableTaskNames: taskNames,
    onPost(url) {
      if (url.endsWith('/run')) {
        this.lanes = lanes(taskName);
        this.rows[0] = { name: taskName, started };
      } else if (url.endsWith('/stop')) {
        this.stoppingTaskNames = [taskName];
      } else {
        assert.fail(`Unexpected action: ${url}`);
      }
      return { status: 202, text: async () => '' };
    }
  }, async ({ elements, state, requests, buttonFor, autoRefresh }) => {
    const runButton = buttonFor(taskName, 'task-run-button');
    const stopButton = () => buttonFor(taskName, 'task-stop-button');
    const siblingStopButton = () => buttonFor(siblingTaskName, 'task-stop-button');
    for (const name of taskNames) {
      for (const [buttonClass, label] of [
        ['task-run-button', 'Run'],
        ['task-pause-button', 'Pause for 1 hour'],
        ['task-stop-button', 'Stop']
      ]) {
        const button = buttonFor(name, buttonClass);
        assert.equal(button.attributes.get('aria-label'), label);
        assert.equal(button.textContent, '');
        assert.equal(button.classes.has('task-action-icon'), true);
      }
    }
    assert.equal(stopButton().disabled, true);
    assert.equal(siblingStopButton().disabled, true);
    assert.equal(buttonFor(otherLaneTaskName, 'task-stop-button'), undefined);
    assert.equal(buttonFor(otherLaneTaskName, 'task-run-button').textContent, 'Run');
    assert.equal(buttonFor(otherLaneTaskName, 'task-pause-button').textContent, 'Pause for 1 hour');

    await runButton.fire('click');
    assert.equal(buttonFor(taskName, 'task-run-button').disabled, true);
    assert.equal(stopButton().disabled, false);
    assert.equal(siblingStopButton().disabled, true);
    await stopButton().fire('click');
    assert.deepEqual(requests.filter(request => request.method === 'POST').map(request => request.url), [
      `/admin/tasks/${encodeURIComponent(taskName)}/run`, `/admin/tasks/${encodeURIComponent(taskName)}/stop`
    ]);
    assert.equal(stopButton().disabled, true);
    assert.match(elements.tasksBody.rows[0].cells[2].textContent, /^STOPPING/);
    assert.match(elements.taskActionStatus.textContent, /Stop requested/);

    state.rows[0] = { name: taskName, started, terminated, error: 'Stopped on request.' };
    state.lanes = lanes();
    state.stoppingTaskNames = [];
    await autoRefresh();
    assert.equal(stopButton().disabled, true);
    assert.equal(buttonFor(taskName, 'task-run-button').disabled, false);
    assert.equal(elements.tasksBody.rows[0].cells[2].textContent, 'STOPPED');
    assert.match(elements.taskActionStatus.textContent, /was stopped/);
    assert.equal(elements.taskActionStatus.classes.has('is-error'), false);

    state.lanes = lanes(siblingTaskName);
    await autoRefresh();
    assert.equal(stopButton().disabled, true);
    assert.equal(siblingStopButton().disabled, false);
  });
});

test('renewal, early resume, and expiry update the pause deadline and preserve the status filter', async () => {
  await withTable({
    rows: [failedTask('Paused error'), { name: 'Paused success', started, terminated }, failedTask('Failed')],
    paused: pausesFor('Paused error', 'Paused success'),
    lanes: [lane('emagApiLane', ['Paused error', 'Paused success', 'Failed'])],
    onPost(url) {
      const taskName = decodeURIComponent(url.split('/')[3]);
      if (url.endsWith('/resume')) delete this.paused[taskName];
      else this.paused[taskName] = '2026-11-26T13:40:00Z';
      return { ok: true, status: 204 };
    }
  }, async ({ elements, state, requests, names, setFilter, buttonFor, autoRefresh }) => {
    setFilter('taskStatusFilter', 'PAUSED');
    assert.deepEqual(names(), ['Paused error', 'Paused success']);
    assert.equal(elements.tasksBody.rows[0].cells[2].textContent, 'PAUSED until 26 Nov, 15:00 Bucharest');
    assert.equal(buttonFor('Paused error', 'task-pause-button').textContent, 'Renew for 1 hour');
    await buttonFor('Paused error', 'task-pause-button').fire('click');
    assert.equal(elements.tasksBody.rows[0].cells[2].textContent, 'PAUSED until 26 Nov, 15:40 Bucharest');
    assert.equal(buttonFor('Paused error', 'task-resume-button').textContent, 'Resume now');
    await buttonFor('Paused error', 'task-resume-button').fire('click');
    assert.deepEqual(names(), ['Paused success']);
    assert.equal(elements.taskStatusFilter.value, 'PAUSED');

    setFilter('taskStatusFilter', 'ERROR');
    assert.deepEqual(names(), ['Paused error', 'Failed']);
    assert.equal(buttonFor('Paused error', 'task-pause-button').textContent, 'Pause for 1 hour');
    assert.equal(buttonFor('Paused error', 'task-resume-button'), undefined);
    await buttonFor('Paused error', 'task-pause-button').fire('click');
    assert.deepEqual(names(), ['Failed']);
    assert.equal(elements.taskStatusFilter.value, 'ERROR');
    assert.deepEqual(requests.filter(request => request.method === 'POST').map(request => request.url), [
      '/admin/tasks/Paused%20error/pause', '/admin/tasks/Paused%20error/resume', '/admin/tasks/Paused%20error/pause'
    ]);
    state.paused = {};
    await autoRefresh();
    assert.deepEqual(names(), ['Paused error', 'Failed']);
  });
});

test('bulk pause and renewal send one request per press and preserve filters, sorting, and hidden activity', async () => {
  let acceptPause;
  const acceptance = new Promise(resolve => { acceptPause = resolve; });
  let nextDeadline = '2026-11-26T13:00:00Z';
  await withTable({
    rows: [failedTask('Zulu'), failedTask('Alpha'), { name: 'Hidden running task', started }],
    lanes: [lane('emagApiLane', ['Zulu', 'Alpha']), lane('googleApiLane', ['Hidden running task'], 'Hidden running task')],
    async onPost() {
      await acceptance;
      const taskNames = this.lanes.flatMap(status => status.taskNames);
      this.paused = Object.fromEntries(taskNames.map(name => [name, nextDeadline]));
      return { ok: true, status: 204 };
    }
  }, async ({ elements, state, requests, names, setFilter, buttonFor, autoRefresh }) => {
    setFilter('taskNameFilter', 'a');
    setFilter('taskLaneFilter', 'emagApiLane');
    setFilter('taskStatusFilter', 'ERROR');
    elements.tasksHead.rows[0].cells[1].children[0].fire('click');
    assert.deepEqual(names(), ['Alpha']);

    const pausing = elements.pauseAllBtn.fire('click');
    assert.equal(elements.pauseAllBtn.disabled, true);
    assert.equal(elements.pauseAllBtn.textContent, 'Pausing...');
    await elements.pauseAllBtn.fire('click');
    assert.equal(requests.filter(request => request.method === 'POST').length, 1);

    acceptPause();
    await pausing;

    assert.deepEqual(requests.filter(request => request.method === 'POST'), [
      { url: '/admin/tasks/pause-all', method: 'POST' }
    ]);
    assert.deepEqual(state.paused, pausesFor('Zulu', 'Alpha', 'Hidden running task'));
    assert.deepEqual(names(), [], 'Paused tasks no longer match the Error filter');
    assert.equal(elements.taskNameFilter.value, 'a');
    assert.equal(elements.taskLaneFilter.value, 'emagApiLane');
    assert.equal(elements.taskStatusFilter.value, 'ERROR');
    assert.equal(elements.pauseAllBtn.disabled, false);
    assert.equal(elements.pauseAllBtn.textContent, 'Pause all for 1 hour');
    assert.match(elements.taskActionStatus.textContent, /Paused.*all tasks.*one hour.*finish before stopping the server/);
    assert.match(elements.taskSchedulerStatus.textContent, /Hidden running task/);

    setFilter('taskNameFilter', '');
    setFilter('taskStatusFilter', 'PAUSED');
    assert.deepEqual(names(), ['Alpha', 'Zulu'], 'Name sorting is retained after the bulk reload');
    assert.equal(buttonFor('Alpha', 'task-pause-button').textContent, 'Renew for 1 hour');
    assert.equal(buttonFor('Alpha', 'task-resume-button').textContent, 'Resume now');
    assert.equal(buttonFor('Alpha', 'task-run-button').disabled, false);
    nextDeadline = '2026-11-26T13:40:00Z';
    await elements.pauseAllBtn.fire('click');
    assert.equal(requests.filter(request => request.method === 'POST' && request.url === '/admin/tasks/pause-all').length, 2);
    assert.ok(elements.tasksBody.rows.every(row => row.cells[2].textContent === 'PAUSED until 26 Nov, 15:40 Bucharest'));

    state.rows[2] = { name: 'Hidden running task', started, terminated };
    state.lanes[1].activeTaskName = null;
    await autoRefresh();
    assert.equal(elements.taskSchedulerStatus.textContent, '');
    assert.deepEqual(names(), ['Alpha', 'Zulu']);
  });
});

test('Resume all resumes hidden paused tasks and preserves filters and sorting', async () => {
  let acceptResume;
  const acceptance = new Promise(resolve => { acceptResume = resolve; });
  await withTable({
    rows: [failedTask('Zulu'), failedTask('Alpha'), failedTask('Hidden paused'), { name: 'Running', started }],
    paused: pausesFor('Zulu', 'Alpha', 'Hidden paused'),
    lanes: [lane('emagApiLane', ['Zulu', 'Alpha']), lane('googleApiLane', ['Hidden paused', 'Running'], 'Running')],
    async onPost() {
      await acceptance;
      this.paused = {};
      return { ok: true, status: 204 };
    }
  }, async ({ elements, state, requests, names, setFilter, buttonFor }) => {
    setFilter('taskNameFilter', 'a');
    setFilter('taskLaneFilter', 'emagApiLane');
    setFilter('taskStatusFilter', 'PAUSED');
    elements.tasksHead.rows[0].cells[1].children[0].fire('click');
    assert.deepEqual(names(), ['Alpha']);

    const resuming = elements.resumeAllBtn.fire('click');
    assert.equal(elements.resumeAllBtn.disabled, true);
    assert.equal(elements.resumeAllBtn.textContent, 'Resuming...');
    await elements.resumeAllBtn.fire('click');
    assert.equal(requests.filter(request => request.method === 'POST').length, 1);
    acceptResume();
    await resuming;

    assert.deepEqual(requests.filter(request => request.method === 'POST'), [
      { url: '/admin/tasks/resume-all', method: 'POST' }
    ]);
    assert.deepEqual(state.paused, {});
    assert.deepEqual(names(), [], 'Resumed tasks no longer match the Paused filter');
    assert.equal(elements.taskNameFilter.value, 'a');
    assert.equal(elements.taskLaneFilter.value, 'emagApiLane');
    assert.equal(elements.taskStatusFilter.value, 'PAUSED');
    assert.equal(elements.resumeAllBtn.disabled, false);
    assert.equal(elements.resumeAllBtn.textContent, 'Resume all now');
    assert.match(elements.taskActionStatus.textContent, /all paused tasks.*resumed/);
    assert.match(elements.taskSchedulerStatus.textContent, /Running/);

    setFilter('taskNameFilter', '');
    setFilter('taskStatusFilter', 'ERROR');
    assert.deepEqual(names(), ['Alpha', 'Zulu']);
    assert.equal(buttonFor('Alpha', 'task-pause-button').textContent, 'Pause for 1 hour');
    setFilter('taskLaneFilter', '');
    assert.deepEqual(names(), ['Alpha', 'Hidden paused', 'Zulu']);
  });
});

for (const [buttonId, buttonText, action] of [
  ['pauseAllBtn', 'Pause all for 1 hour', 'pause'],
  ['resumeAllBtn', 'Resume all now', 'resume']
]) {
  for (const [label, onPost, message] of [
    ['HTTP failure', () => ({ ok: false, status: 503, text: async () => '' }), /HTTP 503/],
    ['expired session', () => ({ ok: true, status: 200, redirected: true }), /sign in again/],
    ['forbidden request', () => ({ ok: false, status: 403 }), new RegExp(`not allowed to ${action} tasks`)],
    ['network failure', () => { throw new Error('Network unavailable'); }, /Network unavailable/]
  ]) {
    test(`${buttonText} reports ${label} and restores the button`, async () => {
      await withTable({ rows: [failedTask('Orders')], onPost }, async ({ elements, state, names }) => {
        await elements[buttonId].fire('click');

        assert.match(elements.taskActionStatus.textContent, message);
        assert.equal(elements.taskActionStatus.classes.has('is-error'), true);
        assert.equal(elements[buttonId].disabled, false);
        assert.equal(elements[buttonId].textContent, buttonText);
        assert.deepEqual(state.paused, {});
        assert.deepEqual(names(), ['Orders']);
      });
    });
  }

  test(`${buttonText} does not submit requests without task-control permission`, async () => {
    await withTable({ canRunTasks: false }, async ({ elements, requests }) => {
      await elements[buttonId].fire('click');
      assert.equal(requests.some(request => request.method === 'POST'), false);
    });
  });
}

test('filter changes preserve a load failure and a successful retry reapplies current filters', async () => {
  await withTable({
    rows: [failedTask('Fetch alpha'), failedTask('Fetch beta')],
    lanes: [lane('emagApiLane', ['Fetch alpha']), lane('googleApiLane', ['Fetch beta'])]
  }, async ({ elements, state, requests, names, setFilter, refresh }) => {
    setFilter('taskNameFilter', 'fetch');
    setFilter('taskStatusFilter', 'ERROR');
    setFilter('taskLaneFilter', 'emagApiLane');
    assert.deepEqual(names(), ['Fetch alpha']);

    const originalConsoleError = console.error;
    const loadErrors = [];
    console.error = error => loadErrors.push(error);
    try {
      state.failTasks = true;
      await refresh();
      assert.match(elements.tasksBody.innerHTML, /Failed to load data/);
      assert.match(elements.taskActionStatus.textContent, /HTTP 503/);
      const failedRequestCount = requests.length;
      setFilter('taskNameFilter', 'beta');
      setFilter('taskLaneFilter', 'googleApiLane');
      setFilter('taskNameFilter', '');
      assert.match(elements.tasksBody.innerHTML, /Failed to load data/);
      assert.match(elements.taskActionStatus.textContent, /HTTP 503/);
      assert.equal(requests.length, failedRequestCount);

      state.failTasks = false;
      await refresh();
      assert.deepEqual(names(), ['Fetch beta']);
      assert.equal(elements.taskActionStatus.textContent, '');
      assert.equal(elements.taskNameFilter.value, '');
      assert.equal(elements.taskStatusFilter.value, 'ERROR');
      assert.equal(elements.taskLaneFilter.value, 'googleApiLane');
      assert.equal(loadErrors.length, 1);
    } finally {
      console.error = originalConsoleError;
    }
  });
});
