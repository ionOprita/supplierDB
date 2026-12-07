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
        <p id="scShipmentConfirmation" role="status" aria-live="polite"></p>
        <button id="scRetry" type="button" hidden>Reîncearcă</button>
        <section id="scReport" hidden aria-labelledby="scHeading">
            <header class="sc-report-heading">
                <h2 id="scHeading"></h2>
                <span id="scRange"></span>
                <small>Cantități în bucăți</small>
            </header>
            <ul class="sc-legend" aria-label="Legenda culorilor">
                <li class="sc-legend-import">Intrare din import</li>
                <li class="sc-legend-low">Stoc redus · cel mult <span id="scLowDays"></span> de zile la ritmul vânzărilor din lună</li>
                <li class="sc-legend-depleted">Stoc epuizat sau deficit</li>
            </ul>
            <p class="sc-help"><strong>+ Import</strong> adaugă un transport în <a id="scImportRegister" href="/private/importuri">registrul Importuri</a>. Deschide totalul intrărilor pentru a vedea baza lunii și dosarele de transport. Alege <strong>Corecție</strong> pentru diferențe de stoc eMAG sau <strong>Valori reale</strong> pentru vânzări verificate și inventar.</p>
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
        <dialog id="scShipmentDialog" aria-labelledby="scShipmentTitle">
            <form id="scShipmentForm">
                <h2 id="scShipmentTitle">Adaugă un transport</h2>
                <p id="scShipmentContext"></p>
                <label for="scShipmentReference">Referință import</label>
                <input id="scShipmentReference" type="text" placeholder="Automat" autocomplete="off">
                <label for="scShipmentQty">Cantitate în acest transport (buc.)</label>
                <input id="scShipmentQty" type="number" step="1" min="1" required inputmode="numeric">
                <p id="scShipmentMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scShipmentSave" type="submit" class="primary-action">Salvează</button>
                    <button id="scShipmentCancel" type="button">Închide</button>
                </div>
            </form>
        </dialog>
        <dialog id="scImportDialog" aria-labelledby="scImportTitle">
            <form id="scImportForm">
                <h2 id="scImportTitle">Modifică baza lunii</h2>
                <p id="scImportContext"></p>
                <label for="scImportQty">Cantitate de bază (buc.)</label>
                <input id="scImportQty" type="number" step="1" min="0" required aria-describedby="scImportSource scImportHelp">
                <small id="scImportSource"></small>
                <small id="scImportHelp">Această cantitate înlocuiește baza din foaie. Transporturile adăugate cu „+ Import” se adună separat.</small>
                <p id="scImportMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scImportSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scImportCancel">Închide</button>
                    <button type="button" id="scImportReset" hidden>Revino la cantitatea din foaie</button>
                    <button type="button" id="scImportReload" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <dialog id="scOffsetDialog" aria-labelledby="scOffsetTitle">
            <form id="scOffsetForm">
                <h2 id="scOffsetTitle">Corecție de stoc eMAG</h2>
                <p id="scOffsetContext"></p>
                <label for="scOffsetQty">Corecția totală a lunii (± buc.)</label>
                <input id="scOffsetQty" type="number" step="1" required aria-describedby="scOffsetSource scOffsetHelp">
                <small id="scOffsetSource"></small>
                <small id="scOffsetHelp">Scade produsele deteriorate sau mutate în alt depozit. Include doar cantitățile care lipsesc din Retrageri. Dacă ai deja −2 bucăți și mai lipsesc 3, introdu −5. Pentru un surplus la inventar, mărește corecția.</small>
                <p id="scOffsetPreview" aria-live="polite"></p>
                <small id="scOffsetInventory"></small>
                <p id="scOffsetMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scOffsetSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scOffsetCancel">Închide</button>
                    <button type="button" id="scOffsetReset" hidden>Revino la corecția din foaie</button>
                    <button type="button" id="scOffsetReload" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <noscript>Activează JavaScript pentru a vedea stocurile pe categorii.</noscript>
    </section>
    <script type="module" src="/js/stocuri-categorii.js"></script>
`)
