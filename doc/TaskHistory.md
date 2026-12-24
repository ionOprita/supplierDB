# Task execution history and daily coverage

Open **System → Tasks → Execution history and daily coverage** to inspect a run or diagnose a gap. The default range is the last 30 days in Europe/Bucharest. Select a task and dates for up to 366 days per query. Expand an error to read or download it.

## Scheduling and retries

Attempts record `RUNNING`, `SUCCESS`, `FAILED` or `INTERRUPTED`. A restart marks unfinished attempts interrupted. Both success and retry intervals are measured from the preceding attempt's **start**. Tasks in the same lane run one at a time. Administrators can use **Run** to bypass the schedule, pause and dependencies when the lane is free. **Pause for 1 hour** suspends automatic starts. Renewing extends the pause to one hour from now. Restarting clears pauses.

| Task | When it runs and what it changes |
| --- | --- |
| Product import and employee tabs | The hourly product import reads `Cons. Date Prod.` and preserves `employee_sheet_tab`. **Update employee sheet tabs in product table** resolves tabs from employees' `Setari` sheets. Successful workbooks commit independently. |
| Ads | Before 07:00 server-local time, for the preceding 31 completed dates. Campaigns and ad sets run before dependent reports. A successful run waits one day, a failed run one hour. |
| Dashboard offers | Hourly from 19:00 until midnight server-local time per seller account, in the same lane as its Ads tasks. The last successful complete fetch replaces that day's snapshot. A manual run captures the current counters. |
| [API product offers](ProductOfferAPI.md) | Hourly during the same evening window for all configured API accounts. Shares the API lane with orders and returns. Saves a separate daily snapshot. |
| Reviews | Fetches active, non-retracted product PNKs between 19:00 and midnight server-local time. The Sheets transfer runs before 07:00 and replaces values from B3 in `Date Recenzii → Introducere date`. Both retry after one hour on failure. |

Dashboard tasks are registered at startup for configured OTP accounts. Each Ads alias must map to a unique `vendor.account`. Collectors need Chromium under the server account. Cache-backed Ads diagnostics use `ads.offline=true` and `AdsJSON/<alias>/`. Offers require live data. [Scheduling definitions](../src/main/java/ro/sellfluence/apphelper/BackgroundJob.java) · [Dashboard snapshots](EmagDashboardAPI.md)

## Read dashboard offers coverage

The coverage calendar tracks dashboard collection only. Check **Fetch API product offers for** in execution history for the independent Marketplace API runs.

| Status | Meaning for this seller and Bucharest date |
| --- | --- |
| Collected | At least one complete live snapshot was saved. Later failures do not remove it. |
| Pending | Today has no successful snapshot or attempted start. |
| Retrying | Today has an attempted start and no successful snapshot. |
| Missing | A monitored day ended without a successful snapshot, including days when the server was offline. |

Coverage begins when the seller's task is registered. Attempts count on their start date and snapshots on their completion date, so a midnight-crossing run can appear on two dates. Later rolling counters cannot recreate a missed day. Signed-in clients can query `GET /app/tasks/history` for attempts and `GET /app/tasks/coverage` for daily coverage. [Report interpretation](ProductPerformance.md)
