@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="overviewDashboard" class="overview-dashboard" aria-label="Daily ordered and returned units">
        <div class="overview-toolbar">
            <div>
                <h2 id="overviewMonth">Current month</h2>
            </div>
            <div class="overview-controls">
                <div class="overview-month-picker-anchor">
                    <button id="overviewMonthSelect" class="overview-month-trigger" type="button"
                            aria-controls="overviewMonthPicker" aria-expanded="false" aria-haspopup="dialog" disabled>Month</button>
                    <div id="overviewMonthPicker" class="overview-month-picker" role="dialog" aria-label="Choose month" hidden>
                        <div class="overview-picker-year">
                            <button id="overviewPreviousYear" type="button" aria-label="Previous year" title="Previous year" disabled>
                                <span aria-hidden="true">←</span>
                            </button>
                            <span id="overviewPickerYear" aria-live="polite" aria-atomic="true"></span>
                            <button id="overviewNextYear" type="button" aria-label="Next year" title="Next year" disabled>
                                <span aria-hidden="true">→</span>
                            </button>
                        </div>
                        <div id="overviewPickerMonths" class="overview-picker-months"></div>
                    </div>
                </div>
                <div class="overview-range-picker-anchor">
                    <button id="overviewRangeSelect" class="overview-range-trigger" type="button"
                            aria-controls="overviewRangePicker" aria-expanded="false" aria-haspopup="dialog" disabled>Date range</button>
                    <div id="overviewRangePicker" class="overview-range-picker" role="dialog" aria-label="Choose date range" hidden>
                        <form id="overviewRangeForm" class="overview-range-form" novalidate>
                            <div class="overview-range-field">
                                <label for="overviewRangeFrom">From</label>
                                <input id="overviewRangeFrom" type="date" aria-describedby="overviewRangeError" required>
                            </div>
                            <div class="overview-range-field">
                                <label for="overviewRangeTo">To</label>
                                <input id="overviewRangeTo" type="date" aria-describedby="overviewRangeError" required>
                            </div>
                            <p id="overviewRangeError" class="overview-range-error" aria-live="polite" aria-atomic="true"></p>
                            <button id="overviewRangeApply" type="submit" class="primary-action">Apply</button>
                        </form>
                    </div>
                </div>
                <button id="overviewRefresh" type="button">Refresh</button>
            </div>
        </div>
        <p id="overviewStatus" class="overview-status" role="status" aria-live="polite">Loading dashboard…</p>
        <p id="overviewUnassigned" class="overview-notice" hidden></p>
        <p id="overviewEmpty" class="overview-empty" hidden>No companies are available.</p>
        <div id="overviewCompanies" class="overview-chart-pair"></div>
        <noscript><p>Enable JavaScript to view the ordered and returned units dashboard.</p></noscript>
    </section>
    <script src="/js/chart.umd.min.js"></script>
    <script type="module" src="/js/overview.js"></script>
`)
