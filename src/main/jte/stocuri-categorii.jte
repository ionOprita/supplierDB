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
            <p class="sc-help">Apasă pe stocul final al unui produs pentru a-l modifica. <strong>Ajustează</strong> modifică vânzările lunare. <strong>+ Import</strong> adaugă un transport în <a id="scImportRegister" href="/private/importuri">registrul Importuri</a>. Deschide totalul intrărilor pentru a vedea baza lunii și dosarele de transport.</p>
            <p id="scCoverage" hidden></p>
            <div id="scProducts"></div>
        </section>
        <dialog id="scClosingDialog" aria-labelledby="scClosingTitle">
            <form id="scClosingForm">
                <h2 id="scClosingTitle">Modifică stocul final</h2>
                <p id="scClosingContext"></p>
                <label for="scClosingQty">Stoc final (buc.)</label>
                <input id="scClosingQty" type="number" step="1" required aria-describedby="scClosingHelp">
                <small id="scClosingHelp">Introdu noul stoc în bucăți întregi. Importurile și vânzările ulterioare vor modifica această valoare.</small>
                <p id="scClosingMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scClosingSave" type="submit" class="primary-action">Salvează</button>
                    <button id="scClosingCancel" type="button">Închide</button>
                    <button id="scClosingReset" type="button" hidden>Anulează ajustarea stocului</button>
                    <button id="scClosingReload" type="button" hidden>Reîncarcă stocul actual</button>
                </div>
            </form>
        </dialog>
        <dialog id="scCorrectionDialog" aria-labelledby="scCorrectionTitle">
            <form id="scCorrectionForm">
                <h2 id="scCorrectionTitle">Ajustează</h2>
                <p id="scCorrectionContext"></p>
                <label for="scCorrectionOperation">Cum vrei să ajustezi vânzările?</label>
                <select id="scCorrectionOperation">
                    <option value="set">Setează totalul vândut</option>
                    <option value="adjust">Ajustează vânzările cu +/−</option>
                </select>
                <p id="scCorrectionSource"></p>
                <label for="scCorrectionQty" id="scCorrectionLabel">Total vândut în lună (buc.)</label>
                <input id="scCorrectionQty" type="number" step="1" required aria-describedby="scCorrectionHelp scCorrectionPreview">
                <small id="scCorrectionHelp"></small>
                <p id="scCorrectionPreview" aria-live="polite"></p>
                <p id="scCorrectionMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scCorrectionSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scCorrectionCancel">Închide</button>
                    <button type="button" id="scCorrectionReset" hidden>Șterge toate corectările de vânzări</button>
                    <button type="button" id="scCorrectionReload" hidden>Reîncarcă valorile salvate</button>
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
        <noscript>Activează JavaScript pentru a vedea stocurile pe categorii.</noscript>
    </section>
    <script type="module" src="/js/stocuri-categorii.js"></script>
`)
