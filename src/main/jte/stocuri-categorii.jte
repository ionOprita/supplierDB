@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="stockCategories" lang="ro" aria-labelledby="title">
        <div class="sc-controls">
            <label for="scGroup">Grup de firme
                <select id="scGroup" disabled></select>
            </label>
            <label for="scCategory">Categorie
                <select id="scCategory" disabled></select>
            </label>
            <div class="sc-period">
                <label for="scMonth">Prima lună afișată</label>
                <div>
                    <button id="scPrevious" type="button" aria-label="Luna precedentă" disabled>‹</button>
                    <input type="month" id="scMonth" disabled>
                    <button id="scNext" type="button" aria-label="Luna următoare" disabled>›</button>
                </div>
            </div>
            <label for="scView">Vizualizare
                <select id="scView" disabled>
                    <option value="summary">Sinteză lunară</option>
                    <option value="sheet">Detalii ca în foaie</option>
                </select>
            </label>
        </div>
        <div id="scNotice" role="status" aria-live="polite"></div>
        <button id="scRetry" type="button" hidden>Reîncearcă</button>
        <section id="scReport" hidden aria-labelledby="scHeading">
            <header class="sc-report-heading">
                <h2 id="scHeading"></h2>
                <span id="scRange"></span>
                <small>Cantități în bucăți</small>
            </header>
            <p class="sc-help">Alege <strong>Import</strong> în luna sosirii pentru a planifica o intrare. Alege <strong>Valori reale</strong> pentru vânzări verificate sau inventar. Lunile cu intrări sunt marcate cu roșu. Dosarele de transport se editează în <a id="scImportRegister" href="/private/importuri">registrul Importuri</a>.</p>
            <p id="scCoverage" hidden></p>
            <div id="scProducts"></div>
        </section>
        <dialog id="scObservation" aria-labelledby="scObservationTitle">
            <form id="scObservationForm">
                <h2 id="scObservationTitle">Valori reale verificate</h2>
                <p id="scObservationContext"></p>
                <label for="scObservedSales" id="scSalesLabel">Vânzări finalizate verificate (buc.)</label>
                <input id="scObservedSales" type="number" step="1" min="0" inputmode="numeric" aria-describedby="scSalesHelp">
                <small id="scSalesHelp"></small>
                <label for="scCountedStock">Stoc inventariat la sfârșitul lunii (buc.)</label>
                <input id="scCountedStock" type="number" step="1" min="0" inputmode="numeric" aria-describedby="scStockHelp">
                <small id="scStockHelp"></small>
                <small id="scObservationAuthor"></small>
                <p id="scObservationMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scSaveObservation" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scCancelObservation">Închide</button>
                    <button type="button" id="scClearObservation" hidden>Șterge valorile reale</button>
                    <button type="button" id="scReloadObservation" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <dialog id="scImportDialog" aria-labelledby="scImportTitle">
            <form id="scImportForm">
                <h2 id="scImportTitle">Planifică intrarea în stoc</h2>
                <p id="scImportContext"></p>
                <label for="scImportQty">Cantitate totală în luna sosirii (buc.)</label>
                <input id="scImportQty" type="number" step="1" min="0" required aria-describedby="scImportSource scImportHelp">
                <small id="scImportSource"></small>
                <small id="scImportHelp">Această cantitate înlocuiește intrarea din foaie pentru produsul și luna alese. Introdu 0 dacă nu mai sosește marfă.</small>
                <p id="scImportMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scImportSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scImportCancel">Închide</button>
                    <button type="button" id="scImportReset" hidden>Revino la cantitatea din foaie</button>
                    <button type="button" id="scImportReload" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <noscript>Activează JavaScript pentru a vedea stocurile pe categorii.</noscript>
    </section>
    <script type="module" src="/js/stocuri-categorii.js"></script>
`)
