@import ro.sellfluence.api.ProfitCalculatorCategory

@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="profitSimulationPage" aria-labelledby="title">
        <p class="muted">Introduceți 14 pentru 14% și 0 pentru un cost sau o rată care nu se aplică. Liniuța indică un rezultat care nu poate fi calculat încă.</p>
        <p id="profitSimulationStatus" class="muted" role="status">Se încarcă simularea comună…</p>
        <button id="profitSimulationRetry" type="button" hidden>Încearcă din nou</button>
        <p id="profitSimulationRateStatus" class="muted" role="status" hidden>Cursul USD/RON al BNR nu este disponibil.</p>
        <div class="profit-simulation">
            <form id="profitSimulationInputs" autocomplete="off" aria-label="Date pentru simulare"
                  data-average-days-per-month="${ProfitCalculatorCategory.AVERAGE_DAYS_PER_MONTH.toPlainString()}"></form>
            <section id="profitSimulationResults" aria-label="Rezultatele simulării"></section>
        </div>
        <noscript><p>Activați JavaScript pentru a folosi simulatorul.</p></noscript>
    </section>
    <script type="module" src="/js/profit-simulation.js"></script>
`)
