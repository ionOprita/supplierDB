@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="stockCentralizer" lang="ro" aria-labelledby="title">
        <label for="centralizerGroup">Grup de firme</label>
        <select id="centralizerGroup" disabled></select>
        <p id="centralizerNotice" role="status" aria-live="polite"></p>
        <button id="centralizerRetry" type="button" hidden>Reîncearcă</button>
        @template.stockForecastLegend(id = "centralizerForecastLegend")
        <div id="centralizerGrid" hidden>
            <table id="centralizerTable" aria-label="Atenționări, luna epuizării și stoc la sfârșitul lunii, în bucăți">
                <thead></thead>
                <tbody></tbody>
            </table>
        </div>
        <noscript>Activează JavaScript pentru a vedea centralizatorul de stoc.</noscript>
    </section>
    <script type="module" src="/js/stocuri-centralizator.js"></script>
`)
