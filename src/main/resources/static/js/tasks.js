import { initTaskTable, sanitizeFileNamePart } from './table-common.js';

export function initTaskErrorDialog(documentRoot = document) {
  const dialog = documentRoot.getElementById('taskErrorDialog');
  const title = documentRoot.getElementById('taskErrorTitle');
  const content = documentRoot.getElementById('taskErrorContent');
  const download = documentRoot.getElementById('taskErrorDownload');
  const close = documentRoot.getElementById('taskErrorClose');
  if (![dialog, title, content, download, close].every(Boolean)) return null;

  let selected = null;
  let opener = null;
  download.disabled = true;

  download.addEventListener('click', () => {
    if (!selected) return;
    const blob = new Blob([selected.error], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const anchor = documentRoot.createElement('a');
    try {
      anchor.href = url;
      anchor.download = `task-error-${sanitizeFileNamePart(selected.taskName) || 'task'}.txt`;
      documentRoot.body.appendChild(anchor);
      anchor.click();
    } finally {
      anchor.remove();
      URL.revokeObjectURL(url);
    }
  });

  close.addEventListener('click', () => dialog.close());
  dialog.addEventListener('close', () => {
    const replacement = opener?.isConnected ? opener
      : Array.from(documentRoot.querySelectorAll('.task-error-button'))
        .find(button => button.dataset.taskName === selected?.taskName);
    const focusTarget = replacement ?? documentRoot.getElementById('refreshBtn');
    selected = null;
    opener = null;
    content.textContent = '';
    download.disabled = true;
    focusTarget?.focus({ preventScroll: true });
  });

  return {
    open(taskName, error, trigger) {
      selected = { taskName, error };
      opener = trigger;
      title.textContent = `Task error: ${taskName}`;
      content.textContent = error;
      content.scrollTop = 0;
      content.scrollLeft = 0;
      download.disabled = false;
      if (!dialog.open) dialog.showModal();
    }
  };
}

export function initStopAllTasksDialog(onStopped, documentRoot = document) {
  const stop = documentRoot.getElementById('stopAllTasksButton');
  const dialog = documentRoot.getElementById('stopAllTasksDialog');
  const status = documentRoot.getElementById('stopAllTasksStatus');
  const confirm = documentRoot.getElementById('stopAllTasksConfirmButton');
  const cancel = documentRoot.getElementById('stopAllTasksCancelButton');
  if (![stop, dialog, status, confirm, cancel].every(Boolean)) return;

  const stopAllUrl = '/admin/tasks/stop-all';
  let confirming = false;
  const setStatus = (message, isError = false) => {
    status.textContent = message;
    status.classList.toggle('is-error', isError);
  };
  async function responseError(response, message) {
    const detail = (await response.text()).trim();
    return new Error(`${message} (HTTP ${response.status}).${detail ? ` ${detail}` : ''}`);
  }

  stop.addEventListener('click', () => {
    if (dialog.open || confirming) return;
    confirm.disabled = false;
    setStatus('');
    dialog.showModal();
  });
  dialog.addEventListener('cancel', event => {
    if (confirming) event.preventDefault();
  });
  dialog.addEventListener('close', () => stop.focus({ preventScroll: true }));

  confirm.addEventListener('click', async () => {
    if (!dialog.open || confirm.disabled) return;
    if (!window.PublicKeyCredential || !navigator.credentials?.get) {
      setStatus('This browser does not support passkeys.', true);
      return;
    }

    confirming = true;
    confirm.disabled = true;
    cancel.disabled = true;
    setStatus('Confirm with your passkey to stop all tasks.');

    let message;
    try {
      const optionsResponse = await fetch(`${stopAllUrl}/options`, {
        method: 'POST', redirect: 'error'
      });
      if (!optionsResponse.ok) {
        throw await responseError(optionsResponse, 'Could not start passkey verification');
      }
      const { requestId, publicKey } = await optionsResponse.json();
      const assertion = await navigator.credentials.get({ publicKey: prepareRequestOptionsFromServer(publicKey) });
      if (!assertion) throw new Error('No passkey response was returned.');

      const verifyResponse = await fetch(`${stopAllUrl}/verify?requestId=${encodeURIComponent(requestId)}`, {
        method: 'POST',
        redirect: 'error',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(assertionCredentialToJSON(assertion))
      });
      if (verifyResponse.status !== 200) {
        throw await responseError(verifyResponse, 'Could not request a stop for all tasks');
      }
      ({ message } = await verifyResponse.json());
    } catch (error) {
      const cancelled = error?.name === 'NotAllowedError' || error?.name === 'AbortError';
      setStatus(cancelled ? 'Passkey confirmation was cancelled.'
        : error?.message || 'Could not request a stop for all tasks.', true);
      confirm.disabled = false;
      return;
    } finally {
      confirming = false;
      cancel.disabled = false;
    }

    dialog.close();
    await onStopped(message);
  });
}

const tasksTable = typeof document === 'undefined' ? null : document.getElementById('tasksTable');
if (tasksTable) {
  const errorDialog = initTaskErrorDialog();
  const { reload, setActionStatus } = initTaskTable({
    tableId: 'tasksTable',
    theadId: 'tasksHead',
    tbodyId: 'tasksBody',
    dataUrl: '/app/tasks',
    activeDataUrl: '/app/tasks/active',
    pausedDataUrl: '/app/tasks/paused?includeExpiry=true',
    actionStatusId: 'taskActionStatus',
    schedulerStatusId: 'taskSchedulerStatus',
    nameFilterInputId: 'taskNameFilter',
    statusFilterSelectId: 'taskStatusFilter',
    laneFilterSelectId: 'taskLaneFilter',
    pauseAllButtonId: 'pauseAllBtn',
    pauseAllUrl: '/admin/tasks/pause-all',
    resumeAllButtonId: 'resumeAllBtn',
    resumeAllUrl: '/admin/tasks/resume-all',
    canRunTasks: tasksTable.dataset.canRun === 'true',
    resultsUrl: name => name === tasksTable.dataset.marketImport ? '/private/tasks/market-reports' : null,
    runUrlBuilder: (taskName) => `/admin/tasks/${encodeURIComponent(taskName)}/run`,
    pauseUrlBuilder: (taskName) => `/admin/tasks/${encodeURIComponent(taskName)}/pause`,
    resumeUrlBuilder: (taskName) => `/admin/tasks/${encodeURIComponent(taskName)}/resume`,
    stopUrlBuilder: (taskName) => `/admin/tasks/${encodeURIComponent(taskName)}/stop`,
    onViewError: (taskName, error, trigger) => errorDialog?.open(taskName, error, trigger),
    refreshIntervalMs: 10_000
  });
  initStopAllTasksDialog(message => {
    setActionStatus(message);
    return reload();
  });
}
