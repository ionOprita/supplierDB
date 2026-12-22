@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <div id="usageDashboard" class="overview-dashboard">
        <section class="overview-card usage-latest" aria-labelledby="usageLatestTitle">
            <h2 id="usageLatestTitle" class="overview-card-title">Latest values</h2>
            <div class="usage-table">
                <table>
                    <thead>
                    <tr>
                        <th scope="col">Metric</th>
                        <th scope="col">Value</th>
                        <th scope="col">Recorded (Bucharest)</th>
                    </tr>
                    </thead>
                    <tbody id="usageLatest">
                    <tr><td colspan="3">Loading usage…</td></tr>
                    </tbody>
                </table>
            </div>
        </section>

        <section aria-labelledby="usageHistoryTitle">
            <div class="usage-history-heading">
                <h2 id="usageHistoryTitle">History</h2>
                <label for="usageRange">Range</label>
                <select id="usageRange" disabled>
                    <option value="24h">Last 24 hours</option>
                    <option value="7d" selected>Last 7 days</option>
                    <option value="30d">Last 30 days</option>
                </select>
            </div>
            <p id="usageStatus" class="overview-status" role="status" aria-live="polite">Loading history…</p>
            <div id="usageCharts" class="overview-chart-pair" hidden>
                <article class="overview-card">
                    <h3 class="overview-card-title">One-minute load average</h3>
                    <div class="overview-chart">
                        <canvas id="usageLoad" role="img" aria-label="One-minute load average over time"></canvas>
                    </div>
                </article>
                <article class="overview-card">
                    <h3 class="overview-card-title">RAM and root disk usage</h3>
                    <div class="overview-chart">
                        <canvas id="usageRatios" role="img" aria-label="Percentage of RAM and root disk used over time"></canvas>
                    </div>
                </article>
                <article class="overview-card">
                    <h3 class="overview-card-title">Process RAM</h3>
                    <div class="overview-chart">
                        <canvas id="usageProcessRam" role="img" aria-label="Java and PostgreSQL proportional resident memory over time"></canvas>
                    </div>
                </article>
                <article class="overview-card">
                    <h3 class="overview-card-title">Directory sizes</h3>
                    <div class="overview-chart">
                        <canvas id="usageDirectories" role="img" aria-label="Disk space used by tracked directories over time"></canvas>
                    </div>
                </article>
            </div>
        </section>
        <noscript><p>Enable JavaScript to view system usage.</p></noscript>
    </div>
    <script src="/js/chart.umd.min.js"></script>
    <script type="module" src="/js/usage.js"></script>
`)
